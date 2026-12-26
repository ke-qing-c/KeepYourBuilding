package com.keepyourbuilding.client;

import com.keepyourbuilding.network.KybPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.resources.model.geometry.BakedQuad;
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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Optimized MC 26.1.2 renderer with 16x16x16 per-section Frustum & render-distance culling,
 * pre-resolved BlockStateModels, single pushPose per section with delta translation, and zero per-block lambda allocation.
 */
public final class KybWorldRenderer {
    private static ModelBlockRenderer cachedModelRenderer;
    private static final BlockPos.MutableBlockPos REUSED_LOCAL_POS = new BlockPos.MutableBlockPos();
    private static final PreviewBlockGetter REUSED_WORLD = new PreviewBlockGetter();
    private static final GhostQuadOutput REUSED_QUAD_OUTPUT = new GhostQuadOutput();

    private KybWorldRenderer() {
    }

    public static void renderWorld(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            Vec3 camPos,
            Frustum frustum
    ) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || camPos == null) return;

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);

        if (KybClientState.config().renderSelectionBox) {
            renderSelection(poseStack, bufferSource);
        }

        Player player = mc.player;
        if (player != null && (KybClientState.isHoldingWand(player)
                || KybClientState.pos1() != null || KybClientState.pos2() != null)) {
            renderLockedRegions(poseStack, bufferSource, mc, camPos, frustum);
        }

        KybClientState.ActivePreview preview = KybClientState.activePreview();
        if (preview != null) {
            renderPreview(poseStack, bufferSource, mc, level, preview, camPos, frustum);
        }

        poseStack.popPose();
        bufferSource.endBatch(RenderTypes.LINES);
        bufferSource.endBatch(RenderTypes.translucentMovingBlock());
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
            boolean ok = KybClientState.isSelectionWithinLimits()
                    && KybClientState.findOverlappingLockedRegion() == null;
            drawLineBox(poseStack, lines, minX, minY, minZ, maxX, maxY, maxZ,
                    ok ? 0.25f : 1.0f,
                    ok ? 0.95f : 0.15f,
                    ok ? 0.85f : 0.15f,
                    0.95f);
        }
    }

    private static void renderLockedRegions(
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            Minecraft mc,
            Vec3 camPos,
            Frustum frustum
    ) {
        List<KybPayloads.LockedRegionView> regions = KybClientState.lockedRegionsForCurrentDimension();
        if (regions.isEmpty()) {
            return;
        }
        double maxDist = (mc.options.getEffectiveRenderDistance() * 16.0) + 24.0;
        BlockPos p1 = KybClientState.pos1();
        BlockPos p2 = KybClientState.pos2();
        boolean hasSel = p1 != null && p2 != null;
        int sMinX = hasSel ? Math.min(p1.getX(), p2.getX()) : 0;
        int sMinY = hasSel ? Math.min(p1.getY(), p2.getY()) : 0;
        int sMinZ = hasSel ? Math.min(p1.getZ(), p2.getZ()) : 0;
        int sMaxX = hasSel ? Math.max(p1.getX(), p2.getX()) : 0;
        int sMaxY = hasSel ? Math.max(p1.getY(), p2.getY()) : 0;
        int sMaxZ = hasSel ? Math.max(p1.getZ(), p2.getZ()) : 0;

        VertexConsumer lines = bufferSource.getBuffer(RenderTypes.LINES);
        for (int i = 0; i < regions.size(); i++) {
            KybPayloads.LockedRegionView r = regions.get(i);
            double minX = r.minX(), minY = r.minY(), minZ = r.minZ();
            double maxX = r.maxX() + 1.0, maxY = r.maxY() + 1.0, maxZ = r.maxZ() + 1.0;

            double halfX = (maxX - minX) * 0.5;
            double halfY = (maxY - minY) * 0.5;
            double halfZ = (maxZ - minZ) * 0.5;
            double cx = minX + halfX - camPos.x;
            double cy = minY + halfY - camPos.y;
            double cz = minZ + halfZ - camPos.z;
            double radius = maxDist + Math.sqrt(halfX * halfX + halfY * halfY + halfZ * halfZ);
            if (cx * cx + cy * cy + cz * cz > radius * radius) {
                continue;
            }
            if (frustum != null && !frustum.isVisible(new AABB(minX, minY, minZ, maxX, maxY, maxZ))) {
                continue;
            }

            boolean hit = hasSel && r.intersects(sMinX, sMinY, sMinZ, sMaxX, sMaxY, sMaxZ);
            if (hit) {
                drawLineBox(poseStack, lines,
                        minX - 0.015, minY - 0.015, minZ - 0.015,
                        maxX + 0.015, maxY + 0.015, maxZ + 0.015,
                        1.0f, 0.05f, 0.05f, 1.0f);
            } else if (r.activeUndo()) {
                drawLineBox(poseStack, lines,
                        minX - 0.004, minY - 0.004, minZ - 0.004,
                        maxX + 0.004, maxY + 0.004, maxZ + 0.004,
                        1.0f, 0.65f, 0.12f, 0.78f);
            } else {
                drawLineBox(poseStack, lines,
                        minX - 0.004, minY - 0.004, minZ - 0.004,
                        maxX + 0.004, maxY + 0.004, maxZ + 0.004,
                        1.0f, 0.28f, 0.22f, 0.72f);
            }
        }
    }

    private static void renderPreview(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            Minecraft mc,
            ClientLevel level,
            KybClientState.ActivePreview preview,
            Vec3 camPos,
            Frustum frustum
    ) {
        preview.ensureBuilt(KybClientState.config().maxPreviewRenderBlocks, mc.getModelManager().getBlockStateModelSet());
        BlockPos origin = preview.origin;
        int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();

        if (KybClientState.config().renderPreviewOutline) {
            KybPayloads.SchematicStatusView st = KybClientState.statusFor(preview.schematicId);
            boolean unused = st == null || "UNUSED".equals(st.statusCode());
            VertexConsumer lines = bufferSource.getBuffer(RenderTypes.LINES);
            drawLineBox(poseStack, lines,
                    ox, oy, oz,
                    ox + preview.outSizeX(), oy + preview.outSizeY(), oz + preview.outSizeZ(),
                    unused ? 0.20f : 1.0f, unused ? 1.0f : 0.70f, unused ? 0.45f : 0.15f, 0.95f);
            drawLineBox(poseStack, lines,
                    ox - 0.01, oy - 0.01, oz - 0.01,
                    ox + 1.01, oy + 1.01, oz + 1.01,
                    1.0f, 1.0f, 0.25f, 1.0f);
        }

        if (cachedModelRenderer == null) {
            cachedModelRenderer = new ModelBlockRenderer(false, false, mc.getBlockColors());
        }
        double maxDist = (mc.options.getEffectiveRenderDistance() * 16.0) + 24.0;
        double maxDistSq = maxDist * maxDist;

        VertexConsumer translucentConsumer = bufferSource.getBuffer(RenderTypes.translucentMovingBlock());
        int alphaByte = Math.max(32, Math.min(240, Math.round(KybClientState.config().hologramAlpha * 255.0f)));
        REUSED_WORLD.reset(level, preview);
        REUSED_QUAD_OUTPUT.reset(poseStack, translucentConsumer, alphaByte);

        List<KybClientState.PreviewSection> sections = preview.sections();
        for (int s = 0; s < sections.size(); s++) {
            KybClientState.PreviewSection sec = sections.get(s);
            double wMinX = ox + sec.minX, wMinY = oy + sec.minY, wMinZ = oz + sec.minZ;
            double wMaxX = ox + sec.maxX, wMaxY = oy + sec.maxY, wMaxZ = oz + sec.maxZ;

            double cx = (wMinX + wMaxX) * 0.5 - camPos.x;
            double cy = (wMinY + wMaxY) * 0.5 - camPos.y;
            double cz = (wMinZ + wMaxZ) * 0.5 - camPos.z;
            if (cx * cx + cy * cy + cz * cz > maxDistSq) {
                continue;
            }
            if (frustum != null && !frustum.isVisible(new AABB(wMinX, wMinY, wMinZ, wMaxX, wMaxY, wMaxZ))) {
                continue;
            }

            // Single pushPose per section + relative delta translate (avoids per-block Matrix4f/3f copies)
            poseStack.pushPose();
            int curX = 0, curY = 0, curZ = 0;
            poseStack.translate(ox, oy, oz);

            int[] coords = sec.packedCoords;
            BlockState[] states = sec.states;
            BlockStateModel[] models = sec.models;
            for (int i = 0; i < coords.length; i++) {
                int p = coords[i];
                int bx = KybClientState.PreviewSection.unpackX(p);
                int by = KybClientState.PreviewSection.unpackY(p);
                int bz = KybClientState.PreviewSection.unpackZ(p);
                poseStack.translate(bx - curX, by - curY, bz - curZ);
                curX = bx;
                curY = by;
                curZ = bz;

                BlockState state = states[i];
                REUSED_LOCAL_POS.set(bx, by, bz);
                try {
                    cachedModelRenderer.tesselateBlock(
                            REUSED_QUAD_OUTPUT,
                            0.0f, 0.0f, 0.0f,
                            REUSED_WORLD, REUSED_LOCAL_POS, state, models[i], state.getSeed(REUSED_LOCAL_POS)
                    );
                } catch (Exception ignored) {
                }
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

        line(pose, consumer, x0, y0, z0, x1, y0, z0, r, g, b, a);
        line(pose, consumer, x1, y0, z0, x1, y0, z1, r, g, b, a);
        line(pose, consumer, x1, y0, z1, x0, y0, z1, r, g, b, a);
        line(pose, consumer, x0, y0, z1, x0, y0, z0, r, g, b, a);

        line(pose, consumer, x0, y1, z0, x1, y1, z0, r, g, b, a);
        line(pose, consumer, x1, y1, z0, x1, y1, z1, r, g, b, a);
        line(pose, consumer, x1, y1, z1, x0, y1, z1, r, g, b, a);
        line(pose, consumer, x0, y1, z1, x0, y1, z0, r, g, b, a);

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
            KybPayloads.LockedRegionView overlap = KybClientState.findOverlappingLockedRegion();
            boolean valid = within && overlap == null;
            Component line2 = !within
                    ? Component.translatable("gui.keepyourbuilding.selection_oversize").withStyle(ChatFormatting.RED)
                    : (overlap != null
                    ? Component.translatable(overlap.activeUndo()
                            ? "gui.keepyourbuilding.selection_overlap_undo"
                            : "gui.keepyourbuilding.selection_overlap", overlap.name()).withStyle(ChatFormatting.RED)
                    : (hasNonVanilla ? Component.translatable("gui.keepyourbuilding.non_vanilla_warning").withStyle(ChatFormatting.RED) : null));
            int w = mc.font.width(line1) + 12;
            int h = 15;
            if (line2 != null) {
                w = Math.max(w, mc.font.width(line2) + 12);
                h += 11;
            }
            graphics.fill(x - 4, y - 4, x + w, y + h, 0x99101A2B);
            graphics.text(mc.font, line1, x, y, valid ? 0xFF80DEEA : 0xFFFF5252);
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

    private static final class GhostQuadOutput implements BlockQuadOutput {
        private PoseStack poseStack;
        private VertexConsumer consumer;
        private int alphaShift;

        void reset(PoseStack poseStack, VertexConsumer consumer, int alpha) {
            this.poseStack = poseStack;
            this.consumer = consumer;
            this.alphaShift = alpha << 24;
        }

        @Override
        public void put(float x, float y, float z, BakedQuad quad, QuadInstance quadInstance) {
            for (int v = 0; v < 4; v++) {
                int c = quadInstance.getColor(v);
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                int nr = Math.min(255, ((r * 217) >> 8) + 22);
                int ng = Math.min(255, ((g * 240) >> 8) + 16);
                int nb = Math.min(255, b + 24);
                quadInstance.setColor(v, alphaShift | (nr << 16) | (ng << 8) | nb);
            }
            quadInstance.setLightCoords(0x00F000F0);
            consumer.putBakedQuad(poseStack.last(), quad, quadInstance);
        }
    }

    private static final class PreviewBlockGetter implements BlockAndTintGetter {
        private ClientLevel realLevel;
        private KybClientState.ActivePreview preview;
        private final BlockPos.MutableBlockPos tintPos = new BlockPos.MutableBlockPos();

        void reset(ClientLevel realLevel, KybClientState.ActivePreview preview) {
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
            BlockPos o = preview.origin;
            tintPos.set(o.getX() + pos.getX(), o.getY() + pos.getY(), o.getZ() + pos.getZ());
            return realLevel.getBlockTint(tintPos, resolver);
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
