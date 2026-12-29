package dev.farmhand;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

public class Bot {
    private static final double REACH = 4.3;

    public String status = "Idle";
    public int done;
    private boolean running, mining, depositing;
    private List<BlockPos> path;
    private BlockPos target, breaking, origin, openChest;
    private final Map<BlockPos, String> replantCustom = new HashMap<>();
    private boolean finishing;
    private final Set<BlockPos> triedChests = new HashSet<>();
    private int fleeing, fleeCooldown;
    private boolean warnedFood;
    private int stuck, fails, wait, eating;
    private String dimension;
    private final Set<BlockPos> skipped = new HashSet<>();
    private final Set<Integer> skippedDrops = new HashSet<>();
    private final Map<BlockPos, Item> replant = new HashMap<>();
    private Minecraft mc;
    private LocalPlayer player;

    public boolean running() { return running; }
    public boolean isMining() { return running && mining; }

    public void toggle() {
        if (running) { stop("Stopped"); return; }
        boolean gather = Config.data.mode == Config.Mode.GATHER;
        boolean area = Config.data.a != null && Config.data.b != null;
        if (!gather && !area) { Config.say("Set both corners first"); return; }
        if (gather && (Config.data.gather == null || Config.data.chests.isEmpty())) { Config.say("Choose a block and a chest first"); return; }
        BlockPos size = area ? Config.max().subtract(Config.min()) : BlockPos.ZERO;
        long volume = (size.getX() + 1L) * (size.getY() + 1L) * (size.getZ() + 1L);
        if (volume > 100_000) { Config.say("Area too big (max 100,000 blocks)"); return; }
        running = true;
        depositing = false;
        done = eating = wait = 0;
        skipped.clear();
        skippedDrops.clear();
        replant.clear();
        replantCustom.clear();
        finishing = false;
        triedChests.clear();
        fleeing = fleeCooldown = 0;
        warnedFood = false;
        origin = Minecraft.getInstance().player.blockPosition();
        resetPath();
        dimension = Minecraft.getInstance().level.dimension().identifier().toString();
        Config.say("Started " + Config.data.mode);
    }

    public void stop(String reason) {
        if (!running) return;
        running = mining = false;
        releaseKeys();
        if (mc != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
        status = "Idle";
        if (reason != null) Config.say(reason + (skipped.isEmpty() ? "" : " (" + skipped.size() + " blocks skipped)"));
    }

    private void releaseKeys() {
        var o = Minecraft.getInstance().options;
        o.keyUp.setDown(false);
        o.keyJump.setDown(false);
        o.keyUse.setDown(false);
        o.keySprint.setDown(false);
    }

    private void resetPath() {
        path = null;
        target = null;
        stuck = fails = 0;
    }

    void tick(Minecraft client) {
        mc = client;
        player = mc.player;
        if (!running) return;
        mining = false;
        releaseKeys();
        if (!player.isAlive() || !mc.level.dimension().identifier().toString().equals(dimension)) {
            stop("Stopped: you died or changed dimension");
            return;
        }
        if (player.isInLava()) { stop("Stopped: lava"); return; }
        if (player.getHealth() <= Config.data.stopHealth && fleeing == 0) {
            stop("Stopped for safety: low health");
            return;
        }
        // Pause while you use your own inventory.
        if (!depositing && mc.screen instanceof AbstractContainerScreen) { status = "Paused (inventory open)"; return; }
        if (flee()) return;
        if (wait > 0) { wait--; return; }
        if (eat()) return;
        if (!depositing && Inv.freeSlots() <= Config.data.freeSlots && !Inv.toDeposit().isEmpty()) {
            if (Config.data.chests.isEmpty()) { stop("Inventory full and no chest set"); return; }
            depositing = true;
            resetPath();
        }
        if (depositing) deposit();
        else if (Config.data.mode == Config.Mode.GATHER) gather();
        else if (Config.data.mode == Config.Mode.FARM) farm();
        else mine();
    }

    private boolean dangerous(Entity e) {
        if (!(e instanceof Enemy) || !e.isAlive() || e.distanceTo(player) > 9
                || Math.abs(e.getY() - player.getY()) > 4) return false;
        String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
        // These leave you alone unless provoked.
        if (id.equals("enderman") || id.equals("zombified_piglin") || id.equals("piglin")) return false;
        return player.hasLineOfSight(e);
    }

    private boolean flee() {
        if (!Config.data.flee) return false;
        if (fleeCooldown > 0) fleeCooldown--;
        Entity threat = null;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (dangerous(e) && (threat == null || e.distanceTo(player) < threat.distanceTo(player))) threat = e;
        }
        if (threat != null && fleeing == 0) {
            resetPath();
            if (player.containerMenu != player.inventoryMenu) player.closeContainer();
            eating = 0;
        }
        if (threat != null) fleeing = 60;
        if (fleeing == 0) return false;
        if (--fleeing == 0) { resetPath(); return false; }
        status = "Running from a mob!";
        if ((path == null || path.isEmpty()) && threat != null && fleeCooldown == 0) {
            BlockPos from = threat.blockPosition(), here = feet();
            BlockPos away = here.offset(Integer.signum(here.getX() - from.getX()) * 16, 0,
                    Integer.signum(here.getZ() - from.getZ()) * 16);
            path = PathFinder.find(here, away, p -> p.distSqr(from) > 196, false, false);
            fleeCooldown = 15;
            if (path == null) Config.say("No clear way out, running anyway");
        }
        if (path == null && threat != null) {
            // No known route: head straight away and jump.
            player.setYRot((float) Math.toDegrees(Math.atan2(player.getZ() - threat.getZ(), player.getX() - threat.getX())) - 90);
            mc.options.keyUp.setDown(true);
            mc.options.keyJump.setDown(true);
        }
        mc.options.keySprint.setDown(true);
        follow();
        return true;
    }

    private boolean eat() {
        if (!Config.data.eat || player.containerMenu != player.inventoryMenu) return false;
        if (eating > 0) {
            eating--;
            // Server lag: keep holding until the bite is finished.
            if (eating == 0 && player.isUsingItem()) eating = 5;
            status = "Eating";
            mc.options.keyUse.setDown(true);
            return true;
        }
        int food = player.getFoodData().getFoodLevel();
        boolean hurt = player.getHealth() < player.getMaxHealth() - 4;
        if (food >= 20 || (food > 14 && !hurt)) return false;
        int slot = Inv.find(Inv::isFood);
        if (slot < 0) {
            if (food <= 6 && !warnedFood) { warnedFood = true; Config.say("Out of food!"); }
            return false;
        }
        Inv.hold(slot);
        player.setXRot(-60);
        mc.options.keyUse.setDown(true);
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        eating = 34;
        return true;
    }

    private BlockPos feet() {
        return BlockPos.containing(player.getX(), player.getY() + 0.2, player.getZ());
    }

    private boolean inReach(BlockPos p) {
        return player.getEyePosition().distanceTo(World.aim(p)) <= REACH;
    }

    private void look(Vec3 to) {
        Vec3 d = to.subtract(player.getEyePosition());
        player.setYRot((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90);
        player.setXRot((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    /** Breaks one block, clearing whatever is in front of it first. */
    private boolean breakBlock(BlockPos p) {
        BlockPos seen = World.sight(player.getEyePosition(), p);
        if (Config.data.mode != Config.Mode.FARM && !seen.equals(p) && World.breakable(seen)) p = seen;
        if (!p.equals(breaking)) stuck = 0;
        BlockState s = World.state(p);
        if (!Inv.holdTool(s)) { stop("No usable tool for " + s.getBlock().getName().getString()); return false; }
        status = "Breaking " + s.getBlock().getName().getString();
        look(World.aim(p));
        Direction face = Direction.getApproximateNearest(player.getEyePosition().subtract(Vec3.atCenterOf(p)));
        mining = true;
        breaking = p;
        mc.gameMode.continueDestroyBlock(p, face);
        player.swing(InteractionHand.MAIN_HAND);
        if (World.state(p).isAir() && (Config.data.mode != Config.Mode.GATHER || p.equals(target))) done++;
        // Very hard or protected blocks: give up after 20 seconds.
        if (++stuck > 400) { skipped.add(p); resetPath(); }
        return true;
    }

    private void mine() {
        if (target == null || World.state(target).isAir() || !World.breakable(target)) {
            resetPath();
            if (collectDrops()) return;
            target = nextBlock();
            if (target == null) {
                if (!Config.data.chests.isEmpty() && !Inv.toDeposit().isEmpty()) { depositing = true; return; }
                stop("Area finished");
                return;
            }
        }
        reachAndBreak();
    }

    private void reachAndBreak() {
        boolean underMe = target.equals(feet().below());
        if (inReach(target) && (!underMe || World.floor(target.below()))) {
            BlockPos seen = World.sight(player.getEyePosition(), target);
            if (seen.equals(target) || World.breakable(seen)) {
                path = null;
                breakBlock(target);
                return;
            }
        }
        BlockPos goalBlock = target;
        walk(goalBlock, p -> p.getCenter().add(0, 1.1, 0).distanceTo(Vec3.atCenterOf(goalBlock)) <= 3.8
                && !p.below().equals(goalBlock), Config.data.digThrough);
    }

    private boolean wanted(BlockPos p) {
        String id = BuiltInRegistries.BLOCK.getKey(World.state(p).getBlock()).toString();
        String want = Config.data.gather;
        return id.equals(want) || id.equals(want.replace(":", ":deepslate_"));
    }

    private void gather() {
        if (done >= Config.data.amount) {
            if (collectDrops()) return;
            finishing = true;
            depositing = true;
            resetPath();
            return;
        }
        if (target == null || !wanted(target) || !World.breakable(target)) {
            resetPath();
            if (collectDrops()) return;
            // Search the selected area, or 24 blocks around the start point.
            boolean area = Config.data.a != null && Config.data.b != null;
            BlockPos min = area ? Config.min() : origin.offset(-24, -16, -24);
            BlockPos max = area ? Config.max() : origin.offset(24, 16, 24);
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(min, max)) {
                double d = p.distSqr(feet());
                if (d < nearest && !skipped.contains(p) && wanted(p) && World.breakable(p)) {
                    nearest = d;
                    target = p.immutable();
                }
            }
            if (target == null) {
                Config.say("No more of that block nearby, bringing back what I have");
                done = Config.data.amount;
                return;
            }
        }
        reachAndBreak();
    }

    /** Highest layer first, nearest block within it. */
    private BlockPos nextBlock() {
        BlockPos min = Config.min(), max = Config.max(), here = feet();
        for (int y = max.getY(); y >= min.getY(); y--) {
            BlockPos found = null;
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(min.getX(), y, min.getZ(), max.getX(), y, max.getZ())) {
                double d = p.distSqr(here);
                if (d < nearest && !skipped.contains(p) && World.breakable(p)) {
                    nearest = d;
                    found = p.immutable();
                }
            }
            if (found != null) return found;
        }
        return null;
    }

    private boolean collectDrops() {
        if (!Config.data.collect || Inv.freeSlots() == 0) return false;
        boolean area = Config.data.a != null && Config.data.b != null;
        BlockPos min = area ? Config.min().offset(-3, -3, -3) : origin.offset(-27, -19, -27);
        BlockPos max = area ? Config.max().offset(3, 3, 3) : origin.offset(27, 19, 27);
        for (var e : mc.level.entitiesForRendering()) {
            if (!(e instanceof ItemEntity) || skippedDrops.contains(e.getId())) continue;
            BlockPos p = e.blockPosition();
            if (p.getX() < min.getX() || p.getX() > max.getX() || p.getY() < min.getY() || p.getY() > max.getY()
                    || p.getZ() < min.getZ() || p.getZ() > max.getZ() || e.distanceTo(player) > 10) continue;
            if (p.equals(feet())) { skippedDrops.add(e.getId()); continue; }
            path = PathFinder.find(feet(), p, p::equals, false, false);
            if (path == null) { skippedDrops.add(e.getId()); continue; }
            status = "Picking up items";
            follow();
            return true;
        }
        return false;
    }

    private void walk(BlockPos aim, java.util.function.Predicate<BlockPos> goal, boolean dig) {
        if (path == null || path.isEmpty()) {
            boolean pillar = Config.data.mode != Config.Mode.FARM && Config.data.pillar
                    && Inv.find(s -> Inv.THROWAWAY.contains(s.getItem())) >= 0;
            path = PathFinder.find(feet(), aim, goal, dig, pillar);
            if (path == null || path.isEmpty()) {
                if (depositing) { triedChests.add(aim); resetPath(); wait = 2; return; }
                skipped.add(aim);
                resetPath();
                wait = 2;
                return;
            }
        }
        status = depositing ? "Going to chest" : "Walking to target";
        follow();
    }

    private void follow() {
        if (path == null || path.isEmpty()) return;
        BlockPos next = path.getFirst(), here = feet();
        double dx = next.getX() + 0.5 - player.getX(), dz = next.getZ() + 0.5 - player.getZ();
        double flat = Math.hypot(dx, dz);
        if (flat < 0.3 && here.getY() == next.getY() && (player.onGround() || player.onClimbable())) {
            path.removeFirst();
            stuck = 0;
            return;
        }
        // Clear the way.
        List<BlockPos> space = new ArrayList<>();
        if (next.getY() > here.getY()) space.add(here.above(2));
        space.add(next.above());
        if (next.getY() < here.getY()) space.add(next.above(2));
        space.add(next);
        for (BlockPos s : space) {
            if (!World.passable(s)) {
                if (World.breakable(s) && inReach(s)) breakBlock(s);
                else path = null;
                return;
            }
        }
        if (++stuck > 80) {
            if (++fails > 3 && target != null) { skipped.add(target); resetPath(); }
            path = null;
            stuck = 0;
            return;
        }
        boolean sameColumn = next.getX() == here.getX() && next.getZ() == here.getZ();
        boolean ladder = World.climbable(here) || World.climbable(next);
        if (sameColumn && next.getY() > here.getY()) {
            if (ladder) mc.options.keyJump.setDown(true);
            else pillarUp(next);
            return;
        }
        if (flat > 0.15) {
            player.setYRot((float) Math.toDegrees(Math.atan2(dz, dx)) - 90);
            player.setXRot(15);
            mc.options.keyUp.setDown(true);
        }
        if (next.getY() > here.getY() && flat < 1.3) mc.options.keyJump.setDown(true);
    }

    private void pillarUp(BlockPos next) {
        int slot = Inv.find(s -> Inv.THROWAWAY.contains(s.getItem()));
        if (slot < 0) { path = null; return; }
        Inv.hold(slot);
        player.setXRot(90);
        mc.options.keyJump.setDown(true);
        BlockPos place = next.below();
        if (player.getY() > next.getY() + 0.05 && World.passable(place)) {
            BlockPos support = place.below();
            var hit = new BlockHitResult(Vec3.atCenterOf(support).add(0, 0.5, 0), Direction.UP, support, false);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        }
    }

    private static Item seedFor(Block b) {
        if (b == Blocks.WHEAT) return Items.WHEAT_SEEDS;
        if (b == Blocks.CARROTS) return Items.CARROT;
        if (b == Blocks.POTATOES) return Items.POTATO;
        if (b == Blocks.BEETROOTS) return Items.BEETROOT_SEEDS;
        if (b == Blocks.NETHER_WART) return Items.NETHER_WART;
        return null;
    }

    private static boolean ripe(BlockState s) {
        if (s.getBlock() instanceof CropBlock crop) return crop.isMaxAge(s);
        if (s.is(Blocks.NETHER_WART)) return s.getValue(NetherWartBlock.AGE) == 3;
        if (Config.data.crops.containsKey(s.toString())) return true;
        // Modded crops with an "age" value.
        if (BuiltInRegistries.BLOCK.getKey(s.getBlock()).getNamespace().equals("minecraft")) return false;
        for (var prop : s.getProperties()) {
            if (prop instanceof IntegerProperty age && age.getName().equals("age")) {
                return s.getValue(age).equals(Collections.max(age.getPossibleValues()));
            }
        }
        return false;
    }

    private void farm() {
        replant.keySet().removeIf(p -> !World.state(p).isAir() && seedFor(World.state(p).getBlock()) != null
                && !ripe(World.state(p)));
        if (target == null || !farmWork(target)) {
            resetPath();
            if (collectDrops()) return;
            target = null;
            double nearest = Double.MAX_VALUE;
            for (BlockPos p : BlockPos.betweenClosed(Config.min(), Config.max().above())) {
                double d = p.distSqr(feet());
                if (d < nearest && !skipped.contains(p) && farmWork(p)) {
                    nearest = d;
                    target = p.immutable();
                }
            }
            if (target == null) {
                status = "Waiting for crops to grow";
                wait = 40;
                if (!Config.data.chests.isEmpty() && Inv.toDeposit().size() >= 1) depositing = true;
                return;
            }
        }
        if (!inReach(target)) {
            BlockPos goalBlock = target;
            walk(goalBlock, p -> p.getCenter().add(0, 1.1, 0).distanceTo(Vec3.atBottomCenterOf(goalBlock)) <= 3.5,
                    false);
            return;
        }
        path = null;
        BlockState s = World.state(target);
        if (ripe(s)) {
            if (Config.data.replant) {
                String learned = Config.data.crops.get(s.toString());
                Item seed = seedFor(s.getBlock());
                if (learned != null) replantCustom.put(target, s.toString());
                else replant.put(target, seed != null ? seed : s.getBlock().asItem());
            }
            breakBlock(target);
        } else {
            Item seed = replant.get(target);
            String custom = Config.data.crops.get(replantCustom.get(target));
            Inv.hold(Inv.find(i -> custom != null ? Config.itemKey(i).equals(custom) : i.is(seed)));
            BlockPos soil = target.below();
            Vec3 top = Vec3.atCenterOf(soil).add(0, 0.45, 0);
            look(top);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(top, Direction.UP, soil, false));
            status = "Replanting";
            replant.remove(target);
            replantCustom.remove(target);
            wait = 4;
        }
    }

    private boolean farmWork(BlockPos p) {
        BlockState s = World.state(p);
        if (ripe(s)) return true;
        String custom = Config.data.crops.get(replantCustom.get(p));
        if (custom != null) return s.isAir() && Inv.find(i -> Config.itemKey(i).equals(custom)) >= 0;
        Item seed = replant.get(p);
        return seed != null && s.isAir() && Inv.find(i -> i.is(seed)) >= 0;
    }

    private void deposit() {
        var menu = player.containerMenu;
        if (menu != player.inventoryMenu) {
            Set<Integer> wanted = Inv.toDeposit();
            for (Slot slot : menu.slots) {
                if (slot.container != player.getInventory() || !wanted.contains(slot.getContainerSlot())) continue;
                // Skip stacks the chest has no room for.
                boolean room = menu.slots.stream().anyMatch(c -> c.container != player.getInventory()
                        && (!c.hasItem() || (c.getItem().getItem() == slot.getItem().getItem()
                        && c.getItem().getCount() < c.getItem().getMaxStackSize())));
                if (!room) continue;
                status = "Storing items";
                mc.gameMode.handleContainerInput(menu.containerId, slot.index, 0, ContainerInput.QUICK_MOVE, player);
                wait = 3;
                return;
            }
            player.closeContainer();
            resetPath();
            // Still holding items: this chest is full, so try the next one.
            if (!Inv.toDeposit().isEmpty()) { triedChests.add(openChest); wait = 5; return; }
            depositing = false;
            triedChests.clear();
            if (finishing) stop("Brought it back");
            return;
        }
        BlockPos chest = Config.data.chests.stream().map(Config::pos).filter(c -> !triedChests.contains(c))
                .min(Comparator.comparingDouble(c -> c.distSqr(feet()))).orElse(null);
        if (chest == null) { stop("All chests are full or unreachable"); return; }
        openChest = chest;
        if (inReach(chest)) {
            // Use the real point and face we can see, servers reject faked ones.
            var hit = mc.level.clip(new ClipContext(player.getEyePosition(), World.aim(chest),
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            if (hit.getBlockPos().equals(chest)) {
                path = null;
                look(hit.getLocation());
                status = "Opening chest";
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                wait = 30;
                if (++stuck > 6) { triedChests.add(chest); resetPath(); }
                return;
            }
        }
        BlockPos goalChest = chest;
        walk(goalChest, p -> {
            Vec3 eye = p.getCenter().add(0, 1.1, 0);
            return eye.distanceTo(World.aim(chest)) <= 3.8 && World.sight(eye, chest).equals(chest);
        }, Config.data.digThrough);
    }
}
