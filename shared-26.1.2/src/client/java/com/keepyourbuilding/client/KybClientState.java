package com.keepyourbuilding.client;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.config.ClientConfig;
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
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class KybClientState {
    private static ClientConfig config;
    private static ClientCredentialStore credentialStore;

    private static BlockPos pos1;
    private static BlockPos pos2;
    private static int cachedNonVanillaCount;
    private static List<String> cachedNonVanillaSamples = List.of();
    private static boolean selectionScanDirty = true;

    private static boolean serverAllowSaving = true;
    private static boolean serverAllowPlacing = true;
    private static int serverMaxSizeX = 128;
    private static int serverMaxSizeY = 256;
    private static int serverMaxSizeZ = 128;
    private static final Map<String, KybPayloads.SchematicStatusView> statusById = new ConcurrentHashMap<>();
    private static String lockedRegionsDimension = "";
    private static List<KybPayloads.LockedRegionView> lockedRegions = List.of();

    private static final ChunkedTransfer.Assembler previewAssembler = new ChunkedTransfer.Assembler();
    private static ActivePreview activePreview;

    /**
     * Compact 16x16x16 spatial bucket with pre-resolved BlockStateModels for zero-lookup, frustum-culled rendering.
     */
    public static final class PreviewSection {
        public final int minX, minY, minZ;
        public final int maxX, maxY, maxZ;
        public final int[] packedCoords;
        public final BlockState[] states;
        public final BlockStateModel[] models;

        PreviewSection(
                int minX, int minY, int minZ,
                int maxX, int maxY, int maxZ,
                int[] packedCoords,
                BlockState[] states,
                BlockStateModel[] models
        ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.packedCoords = packedCoords;
            this.states = states;
            this.models = models;
        }

        public static int pack(int x, int y, int z) {
            return (x & 0x3FF) | ((z & 0x3FF) << 10) | ((y & 0x3FF) << 20);
        }

        public static int unpackX(int packed) { return packed & 0x3FF; }
        public static int unpackZ(int packed) { return (packed >>> 10) & 0x3FF; }
        public static int unpackY(int packed) { return (packed >>> 20) & 0x3FF; }
    }

    public static final class ActivePreview {
        public final String schematicId;
        public final String name;
        public final SchematicData data;
        public BlockPos origin;
        public RotationStep rotation = RotationStep.NONE;
        public MirrorMode mirror = MirrorMode.NONE;
        public boolean ignoreAir = false;

        private BlockState[] resolvedPalette;
        private int outSizeX;
        private int outSizeY;
        private int outSizeZ;
        private List<PreviewSection> sections = List.of();
        private BlockStateModelSet builtForModelSet;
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

        public void ensureBuilt(int maxRenderBlocks, BlockStateModelSet modelSet) {
            if (!cacheDirty && builtForModelSet == modelSet) return;
            this.builtForModelSet = modelSet;

            SchematicTransform.IntVec3 tSize = SchematicTransform.transformedSize(
                    data.sizeX(), data.sizeY(), data.sizeZ(), rotation);
            this.outSizeX = tSize.x();
            this.outSizeY = tSize.y();
            this.outSizeZ = tSize.z();

            List<BlockStateEntry> pal = data.palette();
            int palSize = pal.size();
            BlockState[] resolvedPal = new BlockState[palSize];
            BlockStateModel[] resolvedModels = new BlockStateModel[palSize];
            boolean[] isOpaquePal = new boolean[palSize];
            boolean[] isAirPal = new boolean[palSize];
            for (int i = 0; i < palSize; i++) {
                BlockState st = WorldSchematicEngine.resolveBlockStateClient(pal.get(i), mirror, rotation);
                resolvedPal[i] = st;
                isAirPal[i] = st.isAir();
                if (!isAirPal[i]) {
                    isOpaquePal[i] = st.canOcclude();
                    resolvedModels[i] = modelSet.get(st);
                }
            }
            this.resolvedPalette = resolvedPal;

            int srcSizeX = data.sizeX(), srcSizeZ = data.sizeZ();
            int srcYStride = srcSizeZ * srcSizeX;
            int[] srcIndices = data.blockIndices();

            // Build 16x16x16 spatial sections directly via inverse-transform lookup (zero full-volume temp/retained grids!)
            List<PreviewSection> builtSections = new ArrayList<>();
            int[] secCoords = new int[4096];
            BlockState[] secStates = new BlockState[4096];
            BlockStateModel[] secModels = new BlockStateModel[4096];
            int totalAdded = 0;

            outer:
            for (int sy0 = 0; sy0 < outSizeY; sy0 += 16) {
                int sy1 = Math.min(outSizeY, sy0 + 16);
                for (int sz0 = 0; sz0 < outSizeZ; sz0 += 16) {
                    int sz1 = Math.min(outSizeZ, sz0 + 16);
                    for (int sx0 = 0; sx0 < outSizeX; sx0 += 16) {
                        int sx1 = Math.min(outSizeX, sx0 + 16);
                        int count = 0;
                        int minX = sx1, minY = sy1, minZ = sz1;
                        int maxX = sx0, maxY = sy0, maxZ = sz0;

                        for (int y = sy0; y < sy1; y++) {
                            boolean yInner = y > 0 && y < outSizeY - 1;
                            for (int z = sz0; z < sz1; z++) {
                                boolean zInner = z > 0 && z < outSizeZ - 1;
                                for (int x = sx0; x < sx1; x++) {
                                    int srcIdx = SchematicTransform.inverseTransformBlockIndex(
                                            x, y, z, srcSizeX, srcSizeZ, mirror, rotation);
                                    int pIdx = srcIndices[srcIdx];
                                    if (isAirPal[pIdx]) continue;
                                    if (yInner && zInner && x > 0 && x < outSizeX - 1
                                            && isOpaquePal[srcIndices[srcIdx + srcYStride]]
                                            && isOpaquePal[srcIndices[srcIdx - srcYStride]]
                                            && isOpaquePal[srcIndices[SchematicTransform.inverseTransformBlockIndex(x + 1, y, z, srcSizeX, srcSizeZ, mirror, rotation)]]
                                            && isOpaquePal[srcIndices[SchematicTransform.inverseTransformBlockIndex(x - 1, y, z, srcSizeX, srcSizeZ, mirror, rotation)]]
                                            && isOpaquePal[srcIndices[SchematicTransform.inverseTransformBlockIndex(x, y, z + 1, srcSizeX, srcSizeZ, mirror, rotation)]]
                                            && isOpaquePal[srcIndices[SchematicTransform.inverseTransformBlockIndex(x, y, z - 1, srcSizeX, srcSizeZ, mirror, rotation)]]) {
                                        continue;
                                    }
                                    secCoords[count] = PreviewSection.pack(x, y, z);
                                    secStates[count] = resolvedPal[pIdx];
                                    secModels[count] = resolvedModels[pIdx];
                                    count++;
                                    if (x < minX) minX = x;
                                    if (y < minY) minY = y;
                                    if (z < minZ) minZ = z;
                                    if (x + 1 > maxX) maxX = x + 1;
                                    if (y + 1 > maxY) maxY = y + 1;
                                    if (z + 1 > maxZ) maxZ = z + 1;

                                    totalAdded++;
                                    if (totalAdded >= maxRenderBlocks) {
                                        if (count > 0) {
                                            builtSections.add(new PreviewSection(
                                                    minX, minY, minZ, maxX, maxY, maxZ,
                                                    Arrays.copyOf(secCoords, count),
                                                    Arrays.copyOf(secStates, count),
                                                    Arrays.copyOf(secModels, count)
                                            ));
                                        }
                                        break outer;
                                    }
                                }
                            }
                        }
                        if (count > 0) {
                            builtSections.add(new PreviewSection(
                                    minX, minY, minZ, maxX, maxY, maxZ,
                                    Arrays.copyOf(secCoords, count),
                                    Arrays.copyOf(secStates, count),
                                    Arrays.copyOf(secModels, count)
                            ));
                        }
                    }
                }
            }

            this.sections = builtSections;
            this.cacheDirty = false;
        }

        public BlockState blockAtLocal(int x, int y, int z) {
            if (resolvedPalette == null || x < 0 || y < 0 || z < 0 || x >= outSizeX || y >= outSizeY || z >= outSizeZ) {
                return Blocks.AIR.defaultBlockState();
            }
            int srcIdx = SchematicTransform.inverseTransformBlockIndex(
                    x, y, z, data.sizeX(), data.sizeZ(), mirror, rotation);
            BlockState st = resolvedPalette[data.blockIndices()[srcIdx]];
            return st == null ? Blocks.AIR.defaultBlockState() : st;
        }

        public int outSizeX() { return outSizeX; }
        public int outSizeY() { return outSizeY; }
        public int outSizeZ() { return outSizeZ; }
        public List<PreviewSection> sections() { return sections; }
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
        lockedRegionsDimension = "";
        lockedRegions = List.of();
        previewAssembler.clear();
        activePreview = null;
        pos1 = null;
        pos2 = null;
        selectionScanDirty = true;
        cachedNonVanillaCount = 0;
        cachedNonVanillaSamples = List.of();
    }

    public static String currentDimensionId() {
        ClientLevel level = Minecraft.getInstance().level;
        return level == null ? "" : level.dimension().identifier().toString();
    }

    public static void updateLockedRegions(String dimensionId, List<KybPayloads.LockedRegionView> regions) {
        lockedRegionsDimension = dimensionId == null ? "" : dimensionId;
        lockedRegions = regions == null ? List.of() : List.copyOf(regions);
    }

    public static List<KybPayloads.LockedRegionView> lockedRegionsForCurrentDimension() {
        String dim = currentDimensionId();
        if (dim.isEmpty() || !dim.equals(lockedRegionsDimension)) {
            return List.of();
        }
        return lockedRegions;
    }

    public static KybPayloads.LockedRegionView findOverlappingLockedRegion() {
        if (!hasCompleteSelection()) {
            return null;
        }
        int minX = Math.min(pos1.getX(), pos2.getX());
        int minY = Math.min(pos1.getY(), pos2.getY());
        int minZ = Math.min(pos1.getZ(), pos2.getZ());
        int maxX = Math.max(pos1.getX(), pos2.getX());
        int maxY = Math.max(pos1.getY(), pos2.getY());
        int maxZ = Math.max(pos1.getZ(), pos2.getZ());
        List<KybPayloads.LockedRegionView> list = lockedRegionsForCurrentDimension();
        for (int i = 0; i < list.size(); i++) {
            KybPayloads.LockedRegionView r = list.get(i);
            if (r.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                return r;
            }
        }
        return null;
    }

    private static void refreshLockedRegionsIfDimensionChanged() {
        String dim = currentDimensionId();
        if (!dim.isEmpty() && !dim.equals(lockedRegionsDimension) && Minecraft.getInstance().player != null) {
            KybClientNetwork.requestRefreshAllCredentials();
        }
    }

    public static void onWandLeftClickBlock(BlockPos pos) {
        Player player = Minecraft.getInstance().player;
        if (player != null && player.isShiftKeyDown()) {
            clearSelection();
            player.sendOverlayMessage(
                    Component.translatable("msg.keepyourbuilding.selection_cleared")
                            .withStyle(ChatFormatting.YELLOW)
            );
            return;
        }
        pos1 = pos.immutable();
        selectionScanDirty = true;
        refreshLockedRegionsIfDimensionChanged();
        if (player != null) {
            player.sendOverlayMessage(
                    Component.translatable("msg.keepyourbuilding.pos1_set", formatPos(pos1))
                            .withStyle(ChatFormatting.AQUA)
            );
        }
    }

    public static void onWandRightClickBlock(BlockPos clickedPos, Direction face) {
        Player player = Minecraft.getInstance().player;
        if (activePreview != null) {
            activePreview.origin = clickedPos.relative(face).immutable();
            if (player != null) {
                player.sendOverlayMessage(
                        Component.translatable("msg.keepyourbuilding.anchor_set", formatPos(activePreview.origin))
                                .withStyle(ChatFormatting.GREEN)
                );
            }
            return;
        }
        pos2 = clickedPos.immutable();
        selectionScanDirty = true;
        refreshLockedRegionsIfDimensionChanged();
        if (player != null) {
            player.sendOverlayMessage(
                    Component.translatable("msg.keepyourbuilding.pos2_set", formatPos(pos2))
                            .withStyle(ChatFormatting.GOLD)
            );
        }
    }

    public static boolean onMouseScroll(double scrollDelta) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.screen != null || scrollDelta == 0) {
            return false;
        }
        if (!isHoldingWand(player) || !mc.hasAltDown()) {
            return false;
        }
        int step = scrollDelta > 0 ? 1 : -1;
        Direction look = getPrimaryLookDirection(player);
        if (activePreview != null) {
            activePreview.origin = activePreview.origin.relative(look, step);
            player.sendOverlayMessage(
                    Component.translatable("msg.keepyourbuilding.anchor_set", formatPos(activePreview.origin))
                            .withStyle(ChatFormatting.GREEN)
            );
            return true;
        }
        if (pos2 != null) {
            pos2 = pos2.relative(look, step);
            selectionScanDirty = true;
            player.sendOverlayMessage(
                    Component.translatable("msg.keepyourbuilding.pos2_set", formatPos(pos2))
                            .withStyle(ChatFormatting.GOLD)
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

    public static BlockPos pos1() { return pos1; }
    public static BlockPos pos2() { return pos2; }

    public static void setPos1(BlockPos p) {
        pos1 = p == null ? null : p.immutable();
        selectionScanDirty = true;
        refreshLockedRegionsIfDimensionChanged();
    }

    public static void setPos2(BlockPos p) {
        pos2 = p == null ? null : p.immutable();
        selectionScanDirty = true;
        refreshLockedRegionsIfDimensionChanged();
    }

    public static void clearSelection() {
        pos1 = null;
        pos2 = null;
        cachedNonVanillaCount = 0;
        cachedNonVanillaSamples = List.of();
        selectionScanDirty = false;
    }

    public static void clearSelectionOrPreviewWithFeedback() {
        Player player = Minecraft.getInstance().player;
        if (pos1 != null || pos2 != null) {
            clearSelection();
            if (player != null) {
                player.sendOverlayMessage(
                        Component.translatable("msg.keepyourbuilding.selection_cleared")
                                .withStyle(ChatFormatting.YELLOW)
                );
            }
        } else if (activePreview != null) {
            clearPreview();
            if (player != null) {
                player.sendOverlayMessage(
                        Component.translatable("msg.keepyourbuilding.preview_cleared")
                                .withStyle(ChatFormatting.YELLOW)
                );
            }
        }
    }

    public static boolean hasCompleteSelection() { return pos1 != null && pos2 != null; }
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

        IdentityHashMap<Block, Boolean> nonVanillaCache = new IdentityHashMap<>(64);
        Set<String> samples = new LinkedHashSet<>();
        int count = 0;

        BlockState lastState = Blocks.AIR.defaultBlockState();
        boolean lastNonVanilla = false;

        int minCx = minX >> 4, maxCx = maxX >> 4;
        int minCz = minZ >> 4, maxCz = maxZ >> 4;
        int minSectionY = level.getMinSectionY();
        int maxSectionY = level.getMaxSectionY();
        int startSec = Math.max(minSectionY, minY >> 4);
        int endSec = Math.min(maxSectionY, maxY >> 4);

        for (int cx = minCx; cx <= maxCx; cx++) {
            int xStart = Math.max(minX, cx << 4);
            int xEnd = Math.min(maxX, (cx << 4) + 15);
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!level.hasChunk(cx, cz)) continue;
                LevelChunk chunk = level.getChunk(cx, cz);
                int zStart = Math.max(minZ, cz << 4);
                int zEnd = Math.min(maxZ, (cz << 4) + 15);

                for (int secY = startSec; secY <= endSec; secY++) {
                    LevelChunkSection section = chunk.getSection(secY - minSectionY);
                    if (section.hasOnlyAir()) continue;
                    int yStart = Math.max(minY, secY << 4);
                    int yEnd = Math.min(maxY, (secY << 4) + 15);
                    for (int wy = yStart; wy <= yEnd; wy++) {
                        int ly = wy & 15;
                        for (int wz = zStart; wz <= zEnd; wz++) {
                            int lz = wz & 15;
                            for (int wx = xStart; wx <= xEnd; wx++) {
                                BlockState st = section.getBlockState(wx & 15, ly, lz);
                                if (st == lastState) {
                                    if (lastNonVanilla) count++;
                                    continue;
                                }
                                lastState = st;
                                if (st.isAir()) {
                                    lastNonVanilla = false;
                                    continue;
                                }
                                Block blk = st.getBlock();
                                Boolean cached = nonVanillaCache.get(blk);
                                if (cached == null) {
                                    Identifier rl = BuiltInRegistries.BLOCK.getKey(blk);
                                    boolean nv = !"minecraft".equals(rl.getNamespace());
                                    nonVanillaCache.put(blk, nv);
                                    if (nv && samples.size() < 5) {
                                        samples.add(rl.toString());
                                    }
                                    lastNonVanilla = nv;
                                } else {
                                    lastNonVanilla = cached;
                                }
                                if (lastNonVanilla) {
                                    count++;
                                }
                            }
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

    public static ActivePreview activePreview() { return activePreview; }
    public static void clearPreview() { activePreview = null; }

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
                    player.sendSystemMessage(
                            Component.translatable("msg.keepyourbuilding.preview_loaded", displayName)
                                    .withStyle(ChatFormatting.GREEN)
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
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + mins + "m";
        return mins + "m";
    }
}
