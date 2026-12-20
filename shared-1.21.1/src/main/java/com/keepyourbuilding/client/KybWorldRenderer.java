package com.keepyourbuilding.client;

import com.keepyourbuilding.network.KybPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Renders 3D selection bounding boxes, Pos 1 / Pos 2 markers, translucent 3D ghost-block hologram previews,
 * and a concise HUD status bar.
 */
public final class KybWorldRenderer {
    private static final RandomSource RENDER_RANDOM = RandomSource.create(42L);

    private KybWorldRenderer() {
    }

    public static void renderWorld(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, Camera camera) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;

        Vec3 camPos = camera.getPosition();
        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);

        // 1. Render Selection Box & Corner Markers
        if (KybClientState.config().renderSelectionBox) {
            renderSelection(poseStack, bufferSource);
        }

        // 2. Render 3D Translucent Ghost-Block Hologram Preview
        KybClientState.ActivePreview preview = KybClientState.activePreview();
        if (preview != null) {
            renderPreview(poseStack, bufferSource, level, preview);
        }

        poseStack.popPose();
        bufferSource.endBatch();
    }

    private static void renderSelection(PoseStack poseStack, MultiBufferSource bufferSource) {
        BlockPos p1 = KybClientState.pos1();
        BlockPos p2 = KybClientState.pos2();
        if (p1 == null && p2 == null) return;

        VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());
        if (p1 != null) {
            LevelRenderer.renderLineBox(poseStack, lines,
                    p1.getX() - 0.005, p1.getY() - 0.005, p1.getZ() - 0.005,
                    p1.getX() + 1.005, p1.getY() + 1.005, p1.getZ() + 1.005,
                    0.15f, 0.90f, 1.0f, 1.0f);
        }
        if (p2 != null) {
            LevelRenderer.renderLineBox(poseStack, lines,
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
            float r = ok ? 0.25f : 1.0f;
            float g = ok ? 0.95f : 0.20f;
            float b = ok ? 0.85f : 0.20f;
            LevelRenderer.renderLineBox(poseStack, lines, minX, minY, minZ, maxX, maxY, maxZ, r, g, b, 0.95f);
        }
    }

    private static void renderPreview(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            ClientLevel level,
            KybClientState.ActivePreview preview
    ) {
        preview.ensureBuilt(KybClientState.config().maxPreviewRenderBlocks);
        BlockPos origin = preview.origin;

        // Outline box around preview
        if (KybClientState.config().renderPreviewOutline) {
            KybPayloads.SchematicStatusView st = KybClientState.statusFor(preview.schematicId);
            boolean unused = st == null || "UNUSED".equals(st.statusCode());
            VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());
            LevelRenderer.renderLineBox(poseStack, lines,
                    origin.getX(), origin.getY(), origin.getZ(),
                    origin.getX() + preview.outSizeX(),
                    origin.getY() + preview.outSizeY(),
                    origin.getZ() + preview.outSizeZ(),
                    unused ? 0.20f : 1.0f,
                    unused ? 1.0f : 0.70f,
                    unused ? 0.45f : 0.15f,
                    0.95f);
            // Origin corner highlight
            LevelRenderer.renderLineBox(poseStack, lines,
                    origin.getX() - 0.01, origin.getY() - 0.01, origin.getZ() - 0.01,
                    origin.getX() + 1.01, origin.getY() + 1.01, origin.getZ() + 1.01,
                    1.0f, 1.0f, 0.25f, 1.0f);
        }

        // Translucent 3D Ghost Blocks
        BlockRenderDispatcher dispatcher = Minecraft.getInstance().getBlockRenderer();
        VertexConsumer baseTranslucent = bufferSource.getBuffer(RenderType.translucent());
        int alphaByte = Math.max(32, Math.min(240, Math.round(KybClientState.config().hologramAlpha * 255.0f)));
        GhostVertexConsumer ghostConsumer = new GhostVertexConsumer(baseTranslucent, alphaByte);
        PreviewBlockGetter virtualWorld = new PreviewBlockGetter(level, preview);

        List<KybClientState.RenderableBlock> blocks = preview.visibleSurfaceBlocks();
        BlockPos.MutableBlockPos localPos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < blocks.size(); i++) {
            KybClientState.RenderableBlock rb = blocks.get(i);
            poseStack.pushPose();
            poseStack.translate(origin.getX() + rb.x(), origin.getY() + rb.y(), origin.getZ() + rb.z());
            localPos.set(rb.x(), rb.y(), rb.z());
            RENDER_RANDOM.setSeed(rb.state().getSeed(localPos));
            try {
                dispatcher.renderBatched(rb.state(), localPos, virtualWorld, poseStack, ghostConsumer, true, RENDER_RANDOM);
            } catch (Exception ignored) {
                // Skip unusual custom-rendered modded blocks without crashing hologram
            }
            poseStack.popPose();
        }
    }

    public static void renderHud(GuiGraphics graphics) {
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
            graphics.drawString(mc.font, line1, x, y, 0xFF64FFDA);
            graphics.drawString(mc.font, line2, x, y + 11, 0xFFCFD8DC);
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
            graphics.drawString(mc.font, line1, x, y, within ? 0xFF80DEEA : 0xFFFF5252);
            if (line2 != null) {
                graphics.drawString(mc.font, line2, x, y + 11, 0xFFFF5252);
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

    // ==================== VIRTUAL PREVIEW WORLD & GHOST VERTEX CONSUMER ====================

    private static final class PreviewBlockGetter implements BlockAndTintGetter {
        private final ClientLevel realLevel;
        private final KybClientState.ActivePreview preview;

        PreviewBlockGetter(ClientLevel realLevel, KybClientState.ActivePreview preview) {
            this.realLevel = realLevel;
            this.preview = preview;
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            return realLevel.getShade(direction, shade);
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
        public int getMinBuildHeight() {
            return 0;
        }
    }

    private static final class GhostVertexConsumer implements VertexConsumer {
        private final VertexConsumer delegate;
        private final int alpha;

        GhostVertexConsumer(VertexConsumer delegate, int alpha) {
            this.delegate = delegate;
            this.alpha = alpha;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            delegate.addVertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            int nr = Math.min(255, (int) (r * 0.85f + 22));
            int ng = Math.min(255, (int) (g * 0.94f + 16));
            int nb = Math.min(255, (int) (b * 1.00f + 24));
            delegate.setColor(nr, ng, nb, alpha);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            delegate.setUv(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            delegate.setUv1(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            delegate.setUv2(240, 240);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            delegate.setNormal(x, y, z);
            return this;
        }

        @Override
        public void addVertex(
                float x, float y, float z,
                int color,
                float u, float v,
                int packedOverlay,
                int packedLight,
                float normalX, float normalY, float normalZ
        ) {
            int r = (color >> 16) & 0xFF;
            int g = (color >> 8) & 0xFF;
            int b = color & 0xFF;
            int nr = Math.min(255, (int) (r * 0.85f + 22));
            int ng = Math.min(255, (int) (g * 0.94f + 16));
            int nb = Math.min(255, (int) (b * 1.00f + 24));
            int tinted = (alpha << 24) | (nr << 16) | (ng << 8) | nb;
            delegate.addVertex(x, y, z, tinted, u, v, packedOverlay, 0x00F000F0, normalX, normalY, normalZ);
        }
    }
}
