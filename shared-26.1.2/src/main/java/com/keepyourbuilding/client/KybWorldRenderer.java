package com.keepyourbuilding.client;

import com.keepyourbuilding.network.KybPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Minecraft 26.1.2 world & HUD renderer using modern ModelBlockRenderer / QuadInstance / RenderTypes / GuiGraphicsExtractor.
 */
public final class KybWorldRenderer {
    private static ModelBlockRenderer cachedModelRenderer;

    private KybWorldRenderer() {
    }

    public static void renderWorld(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, Vec3 camPos) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || camPos == null) return;

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);

        if (KybClientState.config().renderSelectionBox) {
            renderSelection(poseStack, bufferSource);
        }

        KybClientState.ActivePreview preview = KybClientState.activePreview();
        if (preview != null) {
            renderPreview(poseStack, bufferSource, mc, level, preview);
        }

        poseStack.popPose();
        bufferSource.endBatch();
    }

    private static void renderSelection(PoseStack poseStack, MultiBufferSource bufferSource) {
        BlockPos p1 = KybClientState.pos1();
        BlockPos p2 = KybClientState.pos2();
        if (p1 == null && p2 == null) return;

        VertexConsumer lines = bufferSource.getBuffer(RenderTypes.LINES);
        if (p1 != null) {
            drawLineBox(poseStack, lines,
                    p1.getX() - 0.005, p1.getY() - 0.005, p1.getZ() - 0.005,
                    p1.getX() + 1.005, p1.getY() + 1.005, p1.getZ() + 1.005,
                    0.15f, 0.90f, 1.0f, 1.0f);
        }
        if (p2 != null) {
            drawLineBox(poseStack, lines,
                    p2.getX() - 0.005, p2.getY() - 0.005, p2.getZ() - 0.005,
                    p2.getX() + 1.005, p2.getY() + 1.005, p2.getZ() + 1.005,
                    1.0f, 0.65f, 0.10f, 1.0f);
        }
        if (p1 != null && p2 != null) {
            int minX = Math.min(p1.getX(), p2.getX());
            int minY = Math.min(p1.getY(), p2.getY());
            int minZ = Math.min(p1.getZ(), p2.getZ());
            int maxX = Math.max(p1.getX(), p2.getX()) + 1;
            int maxY = Math.max(p1.getY(), p2.getY()) + 1;
            int maxZ = Math.max(p1.getZ(), p2.getZ()) + 1;
            boolean ok = KybClientState.isSelectionWithinLimits();
            drawLineBox(poseStack, lines, minX, minY, minZ, maxX, maxY, maxZ,
                    ok ? 0.25f : 1.0f,
                    ok ? 0.95f : 0.20f,
                    ok ? 0.85f : 0.20f,
                    0.95f);
        }
    }

    private static void renderPreview(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            Minecraft mc,
            ClientLevel level,
            KybClientState.ActivePreview preview
    ) {
        preview.ensureBuilt(KybClientState.config().maxPreviewRenderBlocks);
        BlockPos origin = preview.origin;

        if (KybClientState.config().renderPreviewOutline) {
            KybPayloads.SchematicStatusView st = KybClientState.statusFor(preview.schematicId);
            boolean unused = st == null || "UNUSED".equals(st.statusCode());
            VertexConsumer lines = bufferSource.getBuffer(RenderTypes.LINES);
            drawLineBox(poseStack, lines,
                    origin.getX(), origin.getY(), origin.getZ(),
                    origin.getX() + preview.outSizeX(),
                    origin.getY() + preview.outSizeY(),
                    origin.getZ() + preview.outSizeZ(),
                    unused ? 0.20f : 1.0f,
                    unused ? 1.0f : 0.70f,
                    unused ? 0.45f : 0.15f,
                    0.95f);
            drawLineBox(poseStack, lines,
                    origin.getX() - 0.01, origin.getY() - 0.01, origin.getZ() - 0.01,
                    origin.getX() + 1.01, origin.getY() + 1.01, origin.getZ() + 1.01,
                    1.0f, 1.0f, 0.25f, 1.0f);
        }

        if (cachedModelRenderer == null) {
            cachedModelRenderer = new ModelBlockRenderer(false, false, mc.getBlockColors());
        }
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        VertexConsumer translucentConsumer = bufferSource.getBuffer(RenderTypes.translucentMovingBlock());
        int alphaByte = Math.max(32, Math.min(240, Math.round(KybClientState.config().hologramAlpha * 255.0f)));
        PreviewBlockGetter virtualWorld = new PreviewBlockGetter(level, preview);

        List<KybClientState.RenderableBlock> blocks = preview.visibleSurfaceBlocks();
        BlockPos.MutableBlockPos localPos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < blocks.size(); i++) {
            KybClientState.RenderableBlock rb = blocks.get(i);
            BlockStateModel model = modelSet.get(rb.state());
            poseStack.pushPose();
            poseStack.translate(origin.getX() + rb.x(), origin.getY() + rb.y(), origin.getZ() + rb.z());
            localPos.set(rb.x(), rb.y(), rb.z());
            long seed = rb.state().getSeed(localPos);
            try {
                cachedModelRenderer.tesselateBlock(
                        (qx, qy, qz, quad, quadInstance) -> {
                            for (int v = 0; v < 4; v++) {
                                int c = quadInstance.getColor(v);
                                int r = (c >> 16) & 0xFF;
                                int g = (c >> 8) & 0xFF;
                                int b = c & 0xFF;
                                int nr = Math.min(255, (int) (r * 0.85f + 22));
                                int ng = Math.min(255, (int) (g * 0.94f + 16));
                                int nb = Math.min(255, (int) (b * 1.00f + 24));
                                quadInstance.setColor(v, (alphaByte << 24) | (nr << 16) | (ng << 8) | nb);
                            }
                            quadInstance.setLightCoords(0x00F000F0);
                            translucentConsumer.putBakedQuad(poseStack.last(), quad, quadInstance);
                        },
                        0.0f, 0.0f, 0.0f,
                        virtualWorld, localPos, rb.state(), model, seed
                );
            } catch (Exception ignored) {
            }
            poseStack.popPose();
        }
    }

    private static void drawLineBox(
            PoseStack poseStack,
            VertexConsumer consumer,
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            float r, float g, float b, float a
    ) {
        PoseStack.Pose pose = poseStack.last();
        float x0 = (float) minX, y0 = (float) minY, z0 = (float) minZ;
        float x1 = (float) maxX, y1 = (float) maxY, z1 = (float) maxZ;

        // Bottom rectangle
        line(pose, consumer, x0, y0, z0, x1, y0, z0, r, g, b, a);
        line(pose, consumer, x1, y0, z0, x1, y0, z1, r, g, b, a);
        line(pose, consumer, x1, y0, z1, x0, y0, z1, r, g, b, a);
        line(pose, consumer, x0, y0, z1, x0, y0, z0, r, g, b, a);
        // Top rectangle
        line(pose, consumer, x0, y1, z0, x1, y1, z0, r, g, b, a);
        line(pose, consumer, x1, y1, z0, x1, y1, z1, r, g, b, a);
        line(pose, consumer, x1, y1, z1, x0, y1, z1, r, g, b, a);
        line(pose, consumer, x0, y1, z1, x0, y1, z0, r, g, b, a);
        // Vertical pillars
        line(pose, consumer, x0, y0, z0, x0, y1, z0, r, g, b, a);
        line(pose, consumer, x1, y0, z0, x1, y1, z0, r, g, b, a);
        line(pose, consumer, x1, y0, z1, x1, y1, z1, r, g, b, a);
        line(pose, consumer, x0, y0, z1, x0, y1, z1, r, g, b, a);
    }

    private static void line(
            PoseStack.Pose pose, VertexConsumer c,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float r, float g, float b, float a
    ) {
        float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        float nx = len > 0 ? dx / len : 0.0f;
        float ny = len > 0 ? dy / len : 1.0f;
        float nz = len > 0 ? dz / len : 0.0f;
        c.addVertex(pose, x0, y0, z0).setColor(r, g, b, a).setNormal(pose, nx, ny, nz).setLineWidth(2.0f);
        c.addVertex(pose, x1, y1, z1).setColor(r, g, b, a).setNormal(pose, nx, ny, nz).setLineWidth(2.0f);
    }

    public static void renderHud(GuiGraphicsExtractor graphics) {
        if (!KybClientState.config().showPlacementOverlayHud) return;
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.screen != null) return;

        KybClientState.ActivePreview preview = KybClientState.activePreview();
        boolean showSelection = KybClientState.hasCompleteSelection() && KybClientState.isHoldingWand(player);
        if (preview == null && !showSelection) return;

        int x = 8;
        int y = 8;
        if (preview != null) {
            Component line1 = Component.translatable(
                    "hud.keepyourbuilding.preview",
                    preview.name,
                    KybClientState.formatPos(preview.origin),
                    preview.rotation.degrees(),
                    mirrorDisplayName(preview.mirror)
            );
            Component line2 = Component.translatable("hud.keepyourbuilding.preview_hint");
            int w = Math.max(mc.font.width(line1), mc.font.width(line2)) + 12;
            graphics.fill(x - 4, y - 4, x + w, y + 24, 0x99101A2B);
            graphics.text(mc.font, line1, x, y, 0xFF64FFDA);
            graphics.text(mc.font, line2, x, y + 11, 0xFFCFD8DC);
            y += 30;
        }
        if (showSelection) {
            int sx = KybClientState.selectionSizeX();
            int sy = KybClientState.selectionSizeY();
            int sz = KybClientState.selectionSizeZ();
            Component line1 = Component.translatable("hud.keepyourbuilding.selection", sx, sy, sz, sx * sy * sz);
            boolean hasNonVanilla = KybClientState.nonVanillaBlockCount() > 0;
            boolean within = KybClientState.isSelectionWithinLimits();
            Component line2 = !within
                    ? Component.translatable("gui.keepyourbuilding.selection_oversize").withStyle(ChatFormatting.RED)
                    : (hasNonVanilla ? Component.translatable("gui.keepyourbuilding.non_vanilla_warning").withStyle(ChatFormatting.RED) : null);
            int w = mc.font.width(line1) + 12;
            int h = 15;
            if (line2 != null) {
                w = Math.max(w, mc.font.width(line2) + 12);
                h += 11;
            }
            graphics.fill(x - 4, y - 4, x + w, y + h, 0x99101A2B);
            graphics.text(mc.font, line1, x, y, within ? 0xFF80DEEA : 0xFFFF5252);
            if (line2 != null) {
                graphics.text(mc.font, line2, x, y + 11, 0xFFFF5252);
            }
        }
    }

    public static Component mirrorDisplayName(com.keepyourbuilding.core.model.MirrorMode mode) {
        return switch (mode) {
            case LEFT_RIGHT -> Component.translatable("gui.keepyourbuilding.mirror.left_right");
            case FRONT_BACK -> Component.translatable("gui.keepyourbuilding.mirror.front_back");
            case NONE -> Component.translatable("gui.keepyourbuilding.mirror.none");
        };
    }

    private static final class PreviewBlockGetter implements BlockAndTintGetter {
        private final ClientLevel realLevel;
        private final KybClientState.ActivePreview preview;

        PreviewBlockGetter(ClientLevel realLevel, KybClientState.ActivePreview preview) {
            this.realLevel = realLevel;
            this.preview = preview;
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return realLevel.cardinalLighting();
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return realLevel.getLightEngine();
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return realLevel.getBlockTint(preview.origin.offset(pos), resolver);
        }

        @Override
        public int getBrightness(LightLayer lightType, BlockPos pos) {
            return 15;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return preview.blockAtLocal(pos.getX(), pos.getY(), pos.getZ());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return Math.max(256, preview.outSizeY());
        }

        @Override
        public int getMinY() {
            return 0;
        }
    }
}
