package dev.farmhand;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/** Tints protected chunks red: see-through walls plus a red layer at your feet. */
final class ChunkTint {
    static void register() {
        LevelRenderEvents.BEFORE_TRANSLUCENT_TERRAIN.register(ChunkTint::render);
    }

    private static void render(LevelRenderContext context) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || !Config.data.outline || Config.data.protectedChunks.isEmpty()) return;
        Vec3 camera = context.levelState().cameraRenderState.pos;
        PoseStack pose = context.poseStack();
        pose.pushPose();
        pose.translate(-camera.x, -camera.y, -camera.z);
        Matrix4f m = pose.last().pose();
        VertexConsumer out = context.bufferSource().getBuffer(RenderTypes.debugFilledBox());

        int px = mc.player.blockPosition().getX() >> 4, pz = mc.player.blockPosition().getZ() >> 4;
        float feet = (float) Math.floor(mc.player.getY() + 0.2) + 0.03f;
        int wall = ARGB.colorFromFloat(0.12f, 1, 0, 0), floor = ARGB.colorFromFloat(0.22f, 1, 0, 0);
        for (int cx = px - 6; cx <= px + 6; cx++) {
            for (int cz = pz - 6; cz <= pz + 6; cz++) {
                if (!Config.isProtected(new BlockPos(cx * 16, 0, cz * 16))) continue;
                float x = cx * 16, z = cz * 16, X = x + 16, Z = z + 16, low = feet - 24, high = feet + 40;
                quad(out, m, wall, x, low, z, X, low, z, X, high, z, x, high, z);
                quad(out, m, wall, X, low, Z, x, low, Z, x, high, Z, X, high, Z);
                quad(out, m, wall, x, low, Z, x, low, z, x, high, z, x, high, Z);
                quad(out, m, wall, X, low, z, X, low, Z, X, high, Z, X, high, z);
                // Both directions so it shows from above and below.
                quad(out, m, floor, x, feet, z, X, feet, z, X, feet, Z, x, feet, Z);
                quad(out, m, floor, x, feet, Z, X, feet, Z, X, feet, z, x, feet, z);
            }
        }
        pose.popPose();
    }

    private static void quad(VertexConsumer out, Matrix4f m, int color, float... v) {
        for (int i = 0; i < 12; i += 3) out.addVertex(m, v[i], v[i + 1], v[i + 2]).setColor(color);
    }
}
