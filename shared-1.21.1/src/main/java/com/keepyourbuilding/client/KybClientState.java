package com.keepyourbuilding.client;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.config.ClientConfig;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.ClientCredentialStore;
import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.SchematicTransform;
import com.keepyourbuilding.core.net.ChunkedTransfer;
import com.keepyourbuilding.network.KybPayloads;
import com.keepyourbuilding.server.WorldSchematicEngine;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class KybClientState {
    private static ClientConfig config;
    private static ClientCredentialStore credentialStore;

    // Selection state
    private static BlockPos pos1;
    private static BlockPos pos2;
    private static int cachedNonVanillaCount;
    private static List<String> cachedNonVanillaSamples = List.of();
    private static boolean selectionScanDirty = true;

    // Server limits & live credential status
    private static boolean serverAllowSaving = true;
    private static boolean serverAllowPlacing = true;
    private static int serverMaxSizeX = 128;
    private static int serverMaxSizeY = 256;
    private static int serverMaxSizeZ = 128;
    private static final Map<String, KybPayloads.SchematicStatusView> statusById = new ConcurrentHashMap<>();

    // Chunked preview transfer & active hologram state
    private static final ChunkedTransfer.Assembler previewAssembler = new ChunkedTransfer.Assembler();
    private static ActivePreview activePreview;

    public record RenderableBlock(int x, int y, int z, BlockState state) {
    }

    public static final class ActivePreview {
        public final String schematicId;
        public final String name;
        public final SchematicData data;
        public BlockPos origin;
        public RotationStep rotation = RotationStep.NONE;
        public MirrorMode mirror = MirrorMode.NONE;
        public boolean ignoreAir = false;

        private BlockState[] transformedGrid;
        private int outSizeX;
        private int outSizeY;
        private int outSizeZ;
        private List<RenderableBlock> visibleSurfaceBlocks = List.of();
        private boolean cacheDirty = true;

        public ActivePreview(String schematicId, String name, SchematicData data, BlockPos origin) {
            this.schematicId = schematicId;
            this.name = name;
            this.data = data;
            this.origin = origin;
        }

        public void markDirty() {
            this.cacheDirty = true;
        }

        public void ensureBuilt(int maxRenderBlocks) {
            if (!cacheDirty) return;
            SchematicTransform.IntVec3 tSize = SchematicTransform.transformedSize(
                    data.sizeX(), data.sizeY(), data.sizeZ(), rotation);
            this.outSizeX = tSize.x();
            this.outSizeY = tSize.y();
            this.outSizeZ = tSize.z();

            List<BlockStateEntry> pal = data.palette();
            BlockState[] resolvedPal = new BlockState[pal.size()];
            for (int i = 0; i < pal.size(); i++) {
                resolvedPal[i] = WorldSchematicEngine.resolveBlockStateClient(pal.get(i), mirror, rotation);
            }

            int vol = outSizeX * outSizeY * outSizeZ;
            this.transformedGrid = new BlockState[vol];
            for (int y = 0; y < data.sizeY(); y++) {
                for (int z = 0; z < data.sizeZ(); z++) {
                    for (int x = 0; x < data.sizeX(); x++) {
                        int pIdx = data.blockIndices()[data.indexOf(x, y, z)];
                        SchematicTransform.IntVec3 t = SchematicTransform.transformBlock(
                                x, y, z, data.sizeX(), data.sizeZ(), mirror, rotation);
                        int dstIdx = (t.y() * outSizeZ + t.z()) * outSizeX + t.x();
                        transformedGrid[dstIdx] = resolvedPal[pIdx];
                    }
                }
            }

            // Cull completely enclosed opaque interior blocks to keep hologram FPS smooth
            List<RenderableBlock> surface = new ArrayList<>();
            for (int y = 0; y < outSizeY; y++) {
                for (int z = 0; z < outSizeZ; z++) {
                    for (int x = 0; x < outSizeX; x++) {
                        BlockState st = blockAtLocal(x, y, z);
                        if (st.isAir()) continue;
                        if (isFullyEnclosedOpaque(x, y, z)) continue;
                        surface.add(new RenderableBlock(x, y, z, st));
                        if (surface.size() >= maxRenderBlocks) {
                            this.visibleSurfaceBlocks = surface;
                            this.cacheDirty = false;
                            return;
                        }
                    }
                }
            }
            this.visibleSurfaceBlocks = surface;
            this.cacheDirty = false;
        }

        private boolean isFullyEnclosedOpaque(int x, int y, int z) {
            return isOpaqueAt(x + 1, y, z)
                    && isOpaqueAt(x - 1, y, z)
                    && isOpaqueAt(x, y + 1, z)
                    && isOpaqueAt(x, y - 1, z)
                    && isOpaqueAt(x, y, z + 1)
                    && isOpaqueAt(x, y, z - 1);
        }

        private boolean isOpaqueAt(int x, int y, int z) {
            if (x < 0 || y < 0 || z < 0 || x >= outSizeX || y >= outSizeY || z >= outSizeZ) {
                return false;
            }
            BlockState st = blockAtLocal(x, y, z);
            return !st.isAir() && st.canOcclude();
        }

        public BlockState blockAtLocal(int x, int y, int z) {
            if (transformedGrid == null || x < 0 || y < 0 || z < 0 || x >= outSizeX || y >= outSizeY || z >= outSizeZ) {
                return Blocks.AIR.defaultBlockState();
            }
            BlockState st = transformedGrid[(y * outSizeZ + z) * outSizeX + x];
            return st == null ? Blocks.AIR.defaultBlockState() : st;
        }

        public int outSizeX() { return outSizeX; }
        public int outSizeY() { return outSizeY; }
        public int outSizeZ() { return outSizeZ; }
        public List<RenderableBlock> visibleSurfaceBlocks() { return visibleSurfaceBlocks; }
    }

    private KybClientState() {
    }

    public static synchronized void ensureInitialized() {
        if (config != null && credentialStore != null) {
            return;
        }
        Path modConfigDir = KybCommon.platform().getConfigDir().resolve(KybCommon.MOD_ID);
        try {
            config = ClientConfig.loadOrCreate(modConfigDir.resolve("client.json"));
        } catch (IOException e) {
            KybCommon.LOGGER.warn("Failed to load client config, using defaults", e);
            config = new ClientConfig();
        }
        credentialStore = new ClientCredentialStore(modConfigDir.resolve("credentials"));
        try {
            credentialStore.reload();
        } catch (IOException e) {
            KybCommon.LOGGER.warn("Failed to load client credentials", e);
        }
    }

    public static ClientConfig config() {
        ensureInitialized();
        return config;
    }

    public static ClientCredentialStore credentialStore() {
        ensureInitialized();
        return credentialStore;
    }

    public static void onDisconnect() {
        statusById.clear();
        previewAssembler.clear();
        activePreview = null;
    }

    // ==================== WAND INTERACTIONS ====================

    public static void onWandLeftClickBlock(BlockPos pos) {
        pos1 = pos.immutable();
        selectionScanDirty = true;
        Player player = Minecraft.getInstance().player;
        if (player != null) {
            player.displayClientMessage(
                    Component.translatable("msg.keepyourbuilding.pos1_set", formatPos(pos1))
                            .withStyle(ChatFormatting.AQUA),
                    true
            );
        }
    }

    public static void onWandRightClickBlock(BlockPos clickedPos, Direction face) {
        Player player = Minecraft.getInstance().player;
        if (activePreview != null) {
            activePreview.origin = clickedPos.relative(face).immutable();
            if (player != null) {
                player.displayClientMessage(
                        Component.translatable("msg.keepyourbuilding.anchor_set", formatPos(activePreview.origin))
                                .withStyle(ChatFormatting.GREEN),
                        true
                );
            }
            return;
        }
        pos2 = clickedPos.immutable();
        selectionScanDirty = true;
        if (player != null) {
            player.displayClientMessage(
                    Component.translatable("msg.keepyourbuilding.pos2_set", formatPos(pos2))
                            .withStyle(ChatFormatting.GOLD),
                    true
            );
        }
    }

    public static boolean onMouseScroll(double scrollDelta) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.screen != null || scrollDelta == 0) {
            return false;
        }
        if (!isHoldingWand(player) || !net.minecraft.client.gui.screens.Screen.hasAltDown()) {
            return false;
        }
        int step = scrollDelta > 0 ? 1 : -1;
        Direction look = getPrimaryLookDirection(player);
        if (activePreview != null) {
            activePreview.origin = activePreview.origin.relative(look, step);
            player.displayClientMessage(
                    Component.translatable("msg.keepyourbuilding.anchor_set", formatPos(activePreview.origin))
                            .withStyle(ChatFormatting.GREEN),
                    true
            );
            return true;
        }
        if (pos2 != null) {
            pos2 = pos2.relative(look, step);
            selectionScanDirty = true;
            player.displayClientMessage(
                    Component.translatable("msg.keepyourbuilding.pos2_set", formatPos(pos2))
                            .withStyle(ChatFormatting.GOLD),
                    true
            );
            return true;
        }
        return false;
    }

    public static boolean isHoldingWand(Player player) {
        return player.getMainHandItem().is(KybCommon.platform().getBuildingWandItem())
                || player.getOffhandItem().is(KybCommon.platform().getBuildingWandItem());
    }

    private static Direction getPrimaryLookDirection(Player player) {
        float pitch = player.getXRot();
        if (pitch < -55.0f) return Direction.UP;
        if (pitch > 55.0f) return Direction.DOWN;
        return player.getDirection();
    }

    // ==================== SELECTION & NON-VANILLA SCAN ====================

    public static BlockPos pos1() { return pos1; }
    public static BlockPos pos2() { return pos2; }

    public static void setPos1(BlockPos p) {
        pos1 = p == null ? null : p.immutable();
        selectionScanDirty = true;
    }

    public static void setPos2(BlockPos p) {
        pos2 = p == null ? null : p.immutable();
        selectionScanDirty = true;
    }

    public static void clearSelection() {
        pos1 = null;
        pos2 = null;
        cachedNonVanillaCount = 0;
        cachedNonVanillaSamples = List.of();
        selectionScanDirty = false;
    }

    public static boolean hasCompleteSelection() {
        return pos1 != null && pos2 != null;
    }

    public static int selectionSizeX() { return hasCompleteSelection() ? Math.abs(pos1.getX() - pos2.getX()) + 1 : 0; }
    public static int selectionSizeY() { return hasCompleteSelection() ? Math.abs(pos1.getY() - pos2.getY()) + 1 : 0; }
    public static int selectionSizeZ() { return hasCompleteSelection() ? Math.abs(pos1.getZ() - pos2.getZ()) + 1 : 0; }

    public static boolean isSelectionWithinLimits() {
        return hasCompleteSelection()
                && selectionSizeX() <= serverMaxSizeX
                && selectionSizeY() <= serverMaxSizeY
                && selectionSizeZ() <= serverMaxSizeZ;
    }

    public static void ensureSelectionScanned() {
        if (!selectionScanDirty || !hasCompleteSelection()) {
            return;
        }
        selectionScanDirty = false;
        cachedNonVanillaCount = 0;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null || !isSelectionWithinLimits()) {
            cachedNonVanillaSamples = List.of();
            return;
        }
        int minX = Math.min(pos1.getX(), pos2.getX());
        int minY = Math.min(pos1.getY(), pos2.getY());
        int minZ = Math.min(pos1.getZ(), pos2.getZ());
        int maxX = Math.max(pos1.getX(), pos2.getX());
        int maxY = Math.max(pos1.getY(), pos2.getY());
        int maxZ = Math.max(pos1.getZ(), pos2.getZ());

        Set<String> samples = new LinkedHashSet<>();
        int count = 0;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    cursor.set(x, y, z);
                    BlockState st = level.getBlockState(cursor);
                    if (st.isAir()) continue;
                    ResourceLocation rl = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                    if (!"minecraft".equals(rl.getNamespace())) {
                        count++;
                        if (samples.size() < 5) {
                            samples.add(rl.toString());
                        }
                    }
                }
            }
        }
        cachedNonVanillaCount = count;
        cachedNonVanillaSamples = List.copyOf(samples);
    }

    public static int nonVanillaBlockCount() {
        ensureSelectionScanned();
        return cachedNonVanillaCount;
    }

    public static List<String> nonVanillaBlockSamples() {
        ensureSelectionScanned();
        return cachedNonVanillaSamples;
    }

    // ==================== SERVER STATUS & PREVIEW ====================

    public static void updateServerStatus(KybPayloads.S2CCredentialStatusListPayload payload) {
        serverAllowSaving = payload.allowSaving();
        serverAllowPlacing = payload.allowPlacing();
        serverMaxSizeX = payload.maxSizeX();
        serverMaxSizeY = payload.maxSizeY();
        serverMaxSizeZ = payload.maxSizeZ();
        statusById.clear();
        for (KybPayloads.SchematicStatusView v : payload.entries()) {
            statusById.put(v.schematicId(), v);
        }
    }

    public static boolean serverAllowSaving() { return serverAllowSaving; }
    public static boolean serverAllowPlacing() { return serverAllowPlacing; }
    public static int serverMaxSizeX() { return serverMaxSizeX; }
    public static int serverMaxSizeY() { return serverMaxSizeY; }
    public static int serverMaxSizeZ() { return serverMaxSizeZ; }

    public static KybPayloads.SchematicStatusView statusFor(String schematicId) {
        return statusById.get(schematicId);
    }

    public static ActivePreview activePreview() {
        return activePreview;
    }

    public static void clearPreview() {
        activePreview = null;
    }

    public static void rotateActivePreview() {
        if (activePreview != null) {
            activePreview.rotation = activePreview.rotation.next();
            activePreview.markDirty();
        }
    }

    public static void mirrorActivePreview() {
        if (activePreview != null) {
            activePreview.mirror = activePreview.mirror.next();
            activePreview.markDirty();
        }
    }

    public static void acceptPreviewChunk(KybPayloads.S2CPreviewChunkPayload chunkPayload) {
        ChunkedTransfer.Chunk chunk = new ChunkedTransfer.Chunk(
                chunkPayload.transferId(),
                chunkPayload.chunkIndex(),
                chunkPayload.totalChunks(),
                chunkPayload.data()
        );
        previewAssembler.accept(chunk).ifPresent(bytes -> {
            try {
                SchematicData data = SchematicCodec.decode(bytes);
                Player player = Minecraft.getInstance().player;
                BlockPos defaultOrigin = player != null
                        ? player.blockPosition().relative(player.getDirection(), 3)
                        : BlockPos.ZERO;
                String displayName = credentialStore().findBySchematicId(chunkPayload.schematicId())
                        .map(s -> s.credential().name)
                        .orElse(chunkPayload.schematicId());
                KybPayloads.SchematicStatusView st = statusById.get(chunkPayload.schematicId());
                if (st != null && st.name() != null && !st.name().isBlank()) {
                    displayName = st.name();
                }
                activePreview = new ActivePreview(chunkPayload.schematicId(), displayName, data, defaultOrigin);
                if (player != null) {
                    player.displayClientMessage(
                            Component.translatable("msg.keepyourbuilding.preview_loaded", displayName)
                                    .withStyle(ChatFormatting.GREEN),
                            false
                    );
                }
            } catch (IOException e) {
                KybCommon.LOGGER.error("Failed to decode preview schematic", e);
            }
        });
    }

    public static String formatPos(BlockPos pos) {
        return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    public static String formatRemainingTime(long deadlineMillis) {
        long rem = Math.max(0L, deadlineMillis - System.currentTimeMillis());
        long totalMinutes = rem / 60_000L;
        long days = totalMinutes / (60 * 24);
        long hours = (totalMinutes % (60 * 24)) / 60;
        long mins = totalMinutes % 60;
        if (days > 0) {
            return days + "d " + hours + "h";
        }
        if (hours > 0) {
            return hours + "h " + mins + "m";
        }
        return mins + "m";
    }
}
