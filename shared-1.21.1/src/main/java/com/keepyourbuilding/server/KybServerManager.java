package com.keepyourbuilding.server;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.config.ServerConfig;
import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.SchematicTransform;
import com.keepyourbuilding.core.model.UndoSnapshotData;
import com.keepyourbuilding.core.model.VoxelOpList;
import com.keepyourbuilding.core.net.ChunkedTransfer;
import com.keepyourbuilding.core.net.PreviewCache;
import com.keepyourbuilding.core.storage.LockedRegion;
import com.keepyourbuilding.core.storage.RegionOverlapException;
import com.keepyourbuilding.core.storage.SchematicMetadata;
import com.keepyourbuilding.core.storage.SchematicRepository;
import com.keepyourbuilding.core.storage.SchematicState;
import com.keepyourbuilding.network.KybPayloads;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class KybServerManager {
    private static volatile KybServerManager instance;
    private static final AtomicInteger TRANSFER_IDS = new AtomicInteger(1);

    private final MinecraftServer server;
    private final Path configFile;
    private final String worldId;
    private ServerConfig config;
    private SchematicRepository repository;
    private Set<Block> protectedTargetBlocks;

    public record ProgrammaticSaveResult(
            boolean success,
            String errorReason,
            SchematicRepository.SaveResult saveResult,
            LockedRegion conflict
    ) {
    }

    private final PreviewCache previewCache = new PreviewCache(8, 8L * 1024 * 1024);
    private final Map<String, ActiveJob> activeJobs = new ConcurrentHashMap<>();

    private interface ActiveJob {
        boolean tick(int budget);
        SchematicRepository targetRepo();
    }

    private KybServerManager(MinecraftServer server) throws IOException {
        this.server = server;
        this.configFile = KybCommon.platform().getConfigDir().resolve(KybCommon.MOD_ID).resolve("server.json");
        this.worldId = loadOrCreateWorldId(server);
        this.config = ServerConfig.loadOrCreate(this.configFile);
        this.protectedTargetBlocks = WorldSchematicEngine.resolveBlockIdentitySet(this.config.protectedTargetBlockSet);
        Path storageRoot = this.config.resolveStoragePath(KybCommon.platform().getServerRootDir(server));
        this.repository = new SchematicRepository(storageRoot);
        KybCommon.LOGGER.info("KeepYourBuilding initialized. worldId={}, Storage folder: {}", this.worldId, storageRoot);
    }

    private static String loadOrCreateWorldId(MinecraftServer server) throws IOException {
        Path idFile = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("keepyourbuilding_world.id");
        if (Files.exists(idFile)) {
            String existing = Files.readString(idFile, StandardCharsets.UTF_8).trim();
            if (!existing.isEmpty()) {
                return existing;
            }
        }
        Files.createDirectories(idFile.getParent());
        String generated = UUID.randomUUID().toString();
        Files.writeString(idFile, generated, StandardCharsets.UTF_8);
        return generated;
    }

    public static synchronized void onServerStarted(MinecraftServer server) {
        try {
            instance = new KybServerManager(server);
        } catch (IOException e) {
            KybCommon.LOGGER.error("Failed to initialize KeepYourBuilding server manager", e);
        }
    }

    public static synchronized void onServerStopped() {
        if (instance != null) {
            instance.activeJobs.clear();
            instance.previewCache.clear();
            instance = null;
        }
    }

    public static KybServerManager get() {
        return instance;
    }

    public ServerConfig config() {
        return config;
    }

    public SchematicRepository repository() {
        return repository;
    }

    public String worldId() {
        return worldId;
    }

    public void sendLockedRegionsToPlayer(ServerPlayer player) {
        if (player == null) {
            return;
        }
        String dimId = player.serverLevel().dimension().location().toString();
        KybCommon.platform().sendToPlayer(player, buildLockedRegionsPayload(dimId));
    }

    public void broadcastLockedRegionsInDimension(String dimId) {
        if (dimId == null || dimId.isBlank()) {
            return;
        }
        KybPayloads.S2CLockedRegionsPayload pkt = buildLockedRegionsPayload(dimId);
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (dimId.equals(p.serverLevel().dimension().location().toString())) {
                KybCommon.platform().sendToPlayer(p, pkt);
            }
        }
    }

    public void broadcastLockedRegionsToAllPlayers() {
        Map<String, KybPayloads.S2CLockedRegionsPayload> byDim = new HashMap<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String dimId = p.serverLevel().dimension().location().toString();
            KybPayloads.S2CLockedRegionsPayload pkt = byDim.computeIfAbsent(dimId, this::buildLockedRegionsPayload);
            KybCommon.platform().sendToPlayer(p, pkt);
        }
    }

    private KybPayloads.S2CLockedRegionsPayload buildLockedRegionsPayload(String dimId) {
        if (!config.preventOverlappingSelections) {
            return new KybPayloads.S2CLockedRegionsPayload(dimId, List.of());
        }
        List<LockedRegion> locked = repository.listLockedRegions(worldId, dimId, System.currentTimeMillis());
        List<KybPayloads.LockedRegionView> views = new ArrayList<>(Math.min(locked.size(), 512));
        for (LockedRegion r : locked) {
            if (views.size() >= 512) {
                break;
            }
            views.add(new KybPayloads.LockedRegionView(
                    r.schematicId(), r.name(), r.ownerName(),
                    r.minX(), r.minY(), r.minZ(),
                    r.maxX(), r.maxY(), r.maxZ(),
                    r.kind() == LockedRegion.Kind.ACTIVE_UNDO
            ));
        }
        return new KybPayloads.S2CLockedRegionsPayload(dimId, views);
    }

    public void invalidatePreviewCache(String schematicId) {
        previewCache.invalidateByPrefix(schematicId);
    }

    public synchronized void reloadConfig() throws IOException {
        this.config = ServerConfig.loadOrCreate(this.configFile);
        this.protectedTargetBlocks = WorldSchematicEngine.resolveBlockIdentitySet(this.config.protectedTargetBlockSet);
        this.previewCache.clear();
        Path newRoot = this.config.resolveStoragePath(KybCommon.platform().getServerRootDir(server));
        if (!newRoot.equals(this.repository.storageRoot())) {
            this.repository = new SchematicRepository(newRoot);
        } else {
            this.repository.rebuildIndexAndRecoverTransientStates();
        }
        broadcastLockedRegionsToAllPlayers();
    }

    public synchronized void saveConfig() throws IOException {
        this.config.save(this.configFile);
        this.protectedTargetBlocks = WorldSchematicEngine.resolveBlockIdentitySet(this.config.protectedTargetBlockSet);
    }

    public void onServerTick() {
        if (activeJobs.isEmpty()) {
            return;
        }
        int budget = config.blocksPerTick;
        Iterator<Map.Entry<String, ActiveJob>> it = activeJobs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ActiveJob> entry = it.next();
            try {
                boolean done = entry.getValue().tick(budget);
                if (done) {
                    it.remove();
                }
            } catch (Exception e) {
                KybCommon.LOGGER.error("Error ticking job for schematic {}", entry.getKey(), e);
                it.remove();
                try {
                    entry.getValue().targetRepo().abortPlacement(entry.getKey());
                    entry.getValue().targetRepo().abortUndo(entry.getKey());
                    entry.getValue().targetRepo().abortRevoke(entry.getKey());
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ==================== PACKET HANDLERS ====================

    public void handleSaveRequest(ServerPlayer player, KybPayloads.C2SSaveSchematicPayload payload) {
        if (!config.allowSaving) {
            sendResult(player, false, "msg.keepyourbuilding.save_disabled", "", "", false);
            return;
        }
        ServerLevel level = player.serverLevel();
        BlockPos p1 = payload.pos1();
        BlockPos p2 = payload.pos2();

        int minX = Math.min(p1.getX(), p2.getX());
        int minY = Math.min(p1.getY(), p2.getY());
        int minZ = Math.min(p1.getZ(), p2.getZ());
        int maxX = Math.max(p1.getX(), p2.getX());
        int maxY = Math.max(p1.getY(), p2.getY());
        int maxZ = Math.max(p1.getZ(), p2.getZ());

        int sizeX = maxX - minX + 1;
        int sizeY = maxY - minY + 1;
        int sizeZ = maxZ - minZ + 1;

        if (sizeX > config.maxSizeX || sizeZ > config.maxSizeZ || sizeY > config.maxSizeY) {
            sendResult(player, false, "msg.keepyourbuilding.size_exceeded",
                    sizeX + "x" + sizeY + "x" + sizeZ,
                    config.maxSizeX + "x" + config.maxSizeY + "x" + config.maxSizeZ, false);
            return;
        }
        if (minY < level.getMinBuildHeight() || maxY >= level.getMaxBuildHeight()) {
            sendResult(player, false, "msg.keepyourbuilding.out_of_world_height",
                    level.getMinBuildHeight() + ".." + (level.getMaxBuildHeight() - 1), "", false);
            return;
        }
        if (!WorldSchematicEngine.areAllChunksLoaded(level, minX, minZ, maxX, maxZ)) {
            sendResult(player, false, "msg.keepyourbuilding.chunks_unloaded", "", "", false);
            return;
        }

        String dimId = level.dimension().location().toString();
        try {
            if (config.maxSchematicsPerPlayer > 0) {
                int currentCount = repository.countByCreator(player.getStringUUID());
                if (currentCount >= config.maxSchematicsPerPlayer) {
                    sendResult(player, false, "msg.keepyourbuilding.limit_reached",
                            String.valueOf(config.maxSchematicsPerPlayer), "", false);
                    return;
                }
            }
            if (config.preventOverlappingSelections) {
                Optional<LockedRegion> overlap = repository.findOverlappingRegion(
                        worldId, dimId, minX, minY, minZ, maxX, maxY, maxZ, System.currentTimeMillis());
                if (overlap.isPresent()) {
                    LockedRegion c = overlap.get();
                    sendResult(player, false, "msg.keepyourbuilding.save_overlap", c.name(), c.formatBounds(), false);
                    sendLockedRegionsToPlayer(player);
                    return;
                }
            }

            PackOnSaveMode effectivePackMode = config.packOnSaveMode == null ? PackOnSaveMode.FULL_CLEAR : config.packOnSaveMode;
            WorldSchematicEngine.CaptureResult captured = WorldSchematicEngine.captureRegion(level, p1, p2, config, null);
            SchematicRepository.SaveResult saved = repository.saveNewSchematicInRegion(
                    payload.name(),
                    player.getStringUUID(),
                    player.getGameProfile().getName(),
                    captured.data(),
                    worldId,
                    dimId,
                    minX, minY, minZ,
                    maxX, maxY, maxZ,
                    config.preventOverlappingSelections,
                    effectivePackMode
            );

            executePackOnSave(repository, saved.metadata().id, level,
                    new BlockPos(minX, minY, minZ), captured.data(), effectivePackMode, player.getUUID());
            broadcastLockedRegionsInDimension(dimId);

            KybCommon.platform().sendToPlayer(player, new KybPayloads.S2CCredentialIssuedPayload(
                    saved.metadata().id,
                    saved.metadata().name,
                    saved.encodedEnvelope(),
                    saved.metadata().hasNonVanillaBlocks,
                    saved.metadata().nonVanillaBlockCount
            ));
            sendResult(player, true, "msg.keepyourbuilding.save_success",
                    saved.metadata().name,
                    String.valueOf(captured.skippedBlacklistedBlocks()),
                    saved.metadata().hasNonVanillaBlocks);
        } catch (RegionOverlapException e) {
            LockedRegion c = e.conflict();
            sendResult(player, false, "msg.keepyourbuilding.save_overlap", c.name(), c.formatBounds(), false);
            sendLockedRegionsToPlayer(player);
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to save schematic for {}", player.getGameProfile().getName(), e);
            sendResult(player, false, "msg.keepyourbuilding.save_failed", e.getMessage(), "", false);
        }
    }

    private void executePackOnSave(
            SchematicRepository targetRepo,
            String schematicId,
            ServerLevel level,
            BlockPos origin,
            SchematicData data,
            PackOnSaveMode mode,
            UUID notifyPlayerUuid
    ) {
        if (mode == null || mode == PackOnSaveMode.NONE) {
            return;
        }
        if (mode == PackOnSaveMode.CLEAR_CONTAINERS_AND_ENTITIES) {
            WorldSchematicEngine.clearCapturedBlockEntitiesImmediately(level, origin, data, false);
            WorldSchematicEngine.discardCapturedNonPlayerEntitiesInBox(
                    level, origin, data.sizeX(), data.sizeY(), data.sizeZ(), config);
            return;
        }
        // FULL_CLEAR: clear BEs & entities synchronously on tick 0 (zero drops), then batch-clear blocks
        WorldSchematicEngine.clearCapturedBlockEntitiesImmediately(level, origin, data, true);
        WorldSchematicEngine.discardCapturedNonPlayerEntitiesInBox(
                level, origin, data.sizeX(), data.sizeY(), data.sizeZ(), config);
        if (data.nonAirBlockCount() > 0) {
            activeJobs.put(schematicId, new PackClearJob(targetRepo, schematicId, level, origin, data, notifyPlayerUuid));
        }
    }

    public ProgrammaticSaveResult startSaveWithRepo(
            SchematicRepository targetRepo,
            String targetWorldId,
            String name,
            ServerLevel level,
            BlockPos p1,
            BlockPos p2,
            String creatorUuid,
            String creatorName,
            PackOnSaveMode packModeOverride,
            boolean enforceNoOverlap
    ) {
        int minX = Math.min(p1.getX(), p2.getX());
        int minY = Math.min(p1.getY(), p2.getY());
        int minZ = Math.min(p1.getZ(), p2.getZ());
        int maxX = Math.max(p1.getX(), p2.getX());
        int maxY = Math.max(p1.getY(), p2.getY());
        int maxZ = Math.max(p1.getZ(), p2.getZ());
        int sizeX = maxX - minX + 1;
        int sizeY = maxY - minY + 1;
        int sizeZ = maxZ - minZ + 1;
        if (sizeX > config.maxSizeX || sizeZ > config.maxSizeZ || sizeY > config.maxSizeY) {
            return new ProgrammaticSaveResult(false, "size_exceeded", null, null);
        }
        if (minY < level.getMinBuildHeight() || maxY >= level.getMaxBuildHeight()) {
            return new ProgrammaticSaveResult(false, "out_of_world_height", null, null);
        }
        if (!WorldSchematicEngine.areAllChunksLoaded(level, minX, minZ, maxX, maxZ)) {
            return new ProgrammaticSaveResult(false, "chunks_unloaded", null, null);
        }
        String dimId = level.dimension().location().toString();
        String effWorldId = (targetWorldId == null || targetWorldId.isBlank()) ? this.worldId : targetWorldId;
        PackOnSaveMode effectivePackMode = packModeOverride != null
                ? packModeOverride
                : (config.packOnSaveMode == null ? PackOnSaveMode.FULL_CLEAR : config.packOnSaveMode);
        try {
            if (enforceNoOverlap) {
                Optional<LockedRegion> overlap = targetRepo.findOverlappingRegion(
                        effWorldId, dimId, minX, minY, minZ, maxX, maxY, maxZ, System.currentTimeMillis());
                if (overlap.isPresent()) {
                    return new ProgrammaticSaveResult(false, "overlap", null, overlap.get());
                }
            }
            WorldSchematicEngine.CaptureResult captured = WorldSchematicEngine.captureRegion(level, p1, p2, config, null);
            SchematicRepository.SaveResult saved = targetRepo.saveNewSchematicInRegion(
                    name, creatorUuid, creatorName, captured.data(),
                    effWorldId, dimId, minX, minY, minZ, maxX, maxY, maxZ,
                    enforceNoOverlap, effectivePackMode
            );
            executePackOnSave(targetRepo, saved.metadata().id, level,
                    new BlockPos(minX, minY, minZ), captured.data(), effectivePackMode, null);
            if (this.worldId.equals(effWorldId)) {
                broadcastLockedRegionsInDimension(dimId);
            }
            return new ProgrammaticSaveResult(true, "ok", saved, null);
        } catch (RegionOverlapException e) {
            return new ProgrammaticSaveResult(false, "overlap", null, e.conflict());
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed programmatic save {}", name, e);
            return new ProgrammaticSaveResult(false, "error:" + e.getMessage(), null, null);
        }
    }

    public void handleQueryCredentials(ServerPlayer player, KybPayloads.C2SQueryCredentialsPayload payload) {
        long now = System.currentTimeMillis();
        List<KybPayloads.SchematicStatusView> views = new ArrayList<>(payload.entries().size());
        for (KybPayloads.CredentialCheckEntry entry : payload.entries()) {
            SchematicRepository.VerificationResult res = repository.verifyCredential(
                    entry.schematicId(), entry.token(), entry.signature(), config.requireServerSignature);
            if (!res.valid() || res.metadata() == null) {
                if ("revoked".equals(res.reason()) && res.metadata() != null) {
                    SchematicMetadata m = res.metadata();
                    views.add(new KybPayloads.SchematicStatusView(
                            m.id, m.name, m.creatorName, "REVOKED",
                            m.sizeX, m.sizeY, m.sizeZ,
                            m.hasNonVanillaBlocks, m.nonVanillaBlockCount,
                            m.hasActiveRevision, false, 0L,
                            m.lastPlacedDimension == null ? "" : m.lastPlacedDimension,
                            m.lastPlacedX, m.lastPlacedY, m.lastPlacedZ,
                            false, false
                    ));
                } else {
                    views.add(new KybPayloads.SchematicStatusView(
                            entry.schematicId(), "", "",
                            "not_found".equals(res.reason()) ? "NOT_FOUND" : "INVALID",
                            0, 0, 0, false, 0, false, false, 0L, "", 0, 0, 0,
                            false, false
                    ));
                }
            } else {
                SchematicMetadata m = res.metadata();
                boolean undoable = res.undoSnapshotPresent() && m.isUndoWindowOpen(now);
                boolean canRevoke = config.allowPlayerRevokeUnused && m.state == SchematicState.UNUSED;
                boolean dimsMatch = !m.hasActiveRevision
                        || (m.sizeX == (m.sourceMaxX - m.sourceMinX + 1)
                        && m.sizeY == (m.sourceMaxY - m.sourceMinY + 1)
                        && m.sizeZ == (m.sourceMaxZ - m.sourceMinZ + 1));
                boolean willUnpack = canRevoke && m.packedCleared && worldId.equals(m.sourceWorldId) && dimsMatch;
                views.add(new KybPayloads.SchematicStatusView(
                        m.id, m.name, m.creatorName, m.state.name(),
                        m.sizeX, m.sizeY, m.sizeZ,
                        m.hasNonVanillaBlocks, m.nonVanillaBlockCount,
                        m.hasActiveRevision, undoable, m.undoDeadline,
                        m.lastPlacedDimension == null ? "" : m.lastPlacedDimension,
                        m.lastPlacedX, m.lastPlacedY, m.lastPlacedZ,
                        canRevoke, willUnpack
                ));
            }
        }
        KybCommon.platform().sendToPlayer(player, new KybPayloads.S2CCredentialStatusListPayload(
                config.allowSaving, config.allowPlacing,
                config.maxSizeX, config.maxSizeY, config.maxSizeZ,
                views
        ));
        sendLockedRegionsToPlayer(player);
    }

    public void handleRequestPreview(ServerPlayer player, KybPayloads.C2SRequestPreviewPayload payload) {
        try {
            SchematicRepository.VerificationResult res = repository.verifyCredential(
                    payload.schematicId(), payload.token(), payload.signature(), config.requireServerSignature);
            if (!res.valid() || res.metadata() == null) {
                sendResult(player, false, "msg.keepyourbuilding.credential_invalid", "", "", false);
                return;
            }
            SchematicMetadata m = res.metadata();
            String cacheKey = payload.schematicId() + ":" + m.hasActiveRevision + ":" + m.undoCount;
            byte[] previewBytes = previewCache.get(cacheKey);
            if (previewBytes == null) {
                SchematicData data = repository.loadActiveSchematic(payload.schematicId());
                previewBytes = SchematicCodec.encodePreviewOnly(data);
                previewCache.put(cacheKey, previewBytes);
            }
            int transferId = TRANSFER_IDS.getAndIncrement();
            List<ChunkedTransfer.Chunk> chunks = ChunkedTransfer.split(transferId, previewBytes);
            for (ChunkedTransfer.Chunk chunk : chunks) {
                KybCommon.platform().sendToPlayer(player, new KybPayloads.S2CPreviewChunkPayload(
                        payload.schematicId(), chunk.transferId(), chunk.chunkIndex(), chunk.totalChunks(), chunk.data()
                ));
            }
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to send preview for {}", payload.schematicId(), e);
            sendResult(player, false, "msg.keepyourbuilding.internal_error", e.getMessage(), "", false);
        }
    }

    public void handlePlaceRequest(ServerPlayer player, KybPayloads.C2SPlaceSchematicPayload payload) {
        if (!config.allowPlacing) {
            sendResult(player, false, "msg.keepyourbuilding.place_disabled", "", "", false);
            return;
        }
        if (activeJobs.containsKey(payload.schematicId())) {
            sendResult(player, false, "msg.keepyourbuilding.busy", "", "", false);
            return;
        }
        try {
            SchematicRepository.VerificationResult verify = repository.verifyCredential(
                    payload.schematicId(), payload.token(), payload.signature(), config.requireServerSignature);
            if (!verify.valid() || verify.metadata() == null) {
                sendResult(player, false, "msg.keepyourbuilding.credential_invalid", "", "", false);
                return;
            }
            if (verify.metadata().state != SchematicState.UNUSED) {
                sendResult(player, false, "msg.keepyourbuilding.already_used", "", "", false);
                return;
            }

            SchematicData data = repository.loadActiveSchematic(payload.schematicId());
            RotationStep rotation = RotationStep.fromOrdinalSafe(payload.rotationOrd());
            MirrorMode mirror = MirrorMode.fromOrdinalSafe(payload.mirrorOrd());
            SchematicTransform.IntVec3 tSize = SchematicTransform.transformedSize(data.sizeX(), data.sizeY(), data.sizeZ(), rotation);

            ServerLevel level = player.serverLevel();
            BlockPos origin = payload.origin();
            if (origin.getY() < level.getMinBuildHeight() || origin.getY() + tSize.y() > level.getMaxBuildHeight()) {
                sendResult(player, false, "msg.keepyourbuilding.out_of_world_height",
                        level.getMinBuildHeight() + ".." + (level.getMaxBuildHeight() - 1), "", false);
                return;
            }
            if (!WorldSchematicEngine.areAllChunksLoaded(level,
                    origin.getX(), origin.getZ(),
                    origin.getX() + tSize.x() - 1, origin.getZ() + tSize.z() - 1)) {
                sendResult(player, false, "msg.keepyourbuilding.chunks_unloaded", "", "", false);
                return;
            }

            if (!repository.beginPlacement(payload.schematicId(), payload.token(), payload.signature(), config.requireServerSignature)) {
                sendResult(player, false, "msg.keepyourbuilding.already_used", "", "", false);
                return;
            }

            PlacementJob job = new PlacementJob(
                    repository, this.worldId, payload.schematicId(), verify.metadata().name, level, player.getUUID(),
                    player.getGameProfile().getName(), data, origin, rotation, mirror, payload.ignoreAir()
            );
            activeJobs.put(payload.schematicId(), job);
            sendResult(player, true, "msg.keepyourbuilding.place_started",
                    verify.metadata().name, String.valueOf(data.nonAirBlockCount()), false);
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to start placement for {}", payload.schematicId(), e);
            try {
                repository.abortPlacement(payload.schematicId());
            } catch (IOException ignored) {
            }
            sendResult(player, false, "msg.keepyourbuilding.internal_error", e.getMessage(), "", false);
        }
    }

    public void handleUndoRequest(ServerPlayer player, KybPayloads.C2SUndoPlacementPayload payload) {
        startUndoInternal(repository, payload.schematicId(), payload.token(), payload.signature(), false, player.getUUID(), player.getGameProfile().getName());
    }

    public void handleRevokeRequest(ServerPlayer player, KybPayloads.C2SRevokeSchematicPayload payload) {
        if (!config.allowPlayerRevokeUnused) {
            sendResult(player, false, "msg.keepyourbuilding.revoke_disabled", "", "", false);
            return;
        }
        startRevokeInternal(repository, this.worldId, payload.schematicId(), payload.token(), payload.signature(),
                false, true, player.getUUID(), player.getGameProfile().getName());
    }

    public void handleFinalizeRequest(ServerPlayer player, KybPayloads.C2SFinalizePlacementPayload payload) {
        finalizeInternal(repository, this.worldId, payload.schematicId(), payload.token(), payload.signature(),
                false, player.getUUID(), player.getGameProfile().getName());
    }

    public boolean adminForceFinalize(String schematicId, ServerPlayer requesterOrNull, String actorName) {
        return finalizeInternal(repository, this.worldId, schematicId, "", "",
                true, requesterOrNull == null ? null : requesterOrNull.getUUID(), actorName);
    }

    public boolean startFinalizeWithRepo(
            SchematicRepository targetRepo,
            String targetWorldId,
            String schematicId,
            String token,
            String signature,
            String actorName
    ) {
        return finalizeInternal(targetRepo, targetWorldId, schematicId, token, signature, false, null, actorName);
    }

    private boolean finalizeInternal(
            SchematicRepository targetRepo,
            String targetWorldId,
            String schematicId,
            String token,
            String signature,
            boolean adminBypass,
            UUID notifyPlayerUuid,
            String actorName
    ) {
        ServerPlayer player = notifyPlayerUuid == null ? null : server.getPlayerList().getPlayer(notifyPlayerUuid);
        if (activeJobs.containsKey(schematicId)) {
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.busy", "", "", false);
            return false;
        }
        try {
            Optional<SchematicMetadata> finalizedOpt = targetRepo.finalizePlacement(
                    schematicId, token, signature, config.requireServerSignature, adminBypass, actorName);
            if (finalizedOpt.isEmpty()) {
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.finalize_unavailable", "", "", false);
                return false;
            }
            SchematicMetadata m = finalizedOpt.get();
            String effWorldId = (targetWorldId == null || targetWorldId.isBlank()) ? this.worldId : targetWorldId;
            if (this.worldId.equals(effWorldId) && m.lastPlacedDimension != null) {
                broadcastLockedRegionsInDimension(m.lastPlacedDimension);
            }
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.finalize_complete", m.name, "", false);
            }
            return true;
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to finalize placement for {}", schematicId, e);
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.internal_error", e.getMessage(), "", false);
            return false;
        }
    }

    public boolean adminForceUndo(String schematicId, ServerPlayer requesterOrNull, String actorName) {
        return startUndoInternal(repository, schematicId, "", "", true,
                requesterOrNull == null ? null : requesterOrNull.getUUID(), actorName);
    }

    public boolean adminForceRevoke(String schematicId, ServerPlayer requesterOrNull, String actorName, boolean unpackIfPossible) {
        return startRevokeInternal(repository, this.worldId, schematicId, "", "",
                true, unpackIfPossible, requesterOrNull == null ? null : requesterOrNull.getUUID(), actorName);
    }

    public boolean startRevokeWithRepo(
            SchematicRepository targetRepo,
            String targetWorldId,
            String schematicId,
            String token,
            String signature,
            String actorName,
            boolean unpackIfPossible
    ) {
        return startRevokeInternal(targetRepo, targetWorldId, schematicId, token, signature,
                false, unpackIfPossible, null, actorName);
    }

    private boolean startRevokeInternal(
            SchematicRepository targetRepo,
            String targetWorldId,
            String schematicId,
            String token,
            String signature,
            boolean adminBypass,
            boolean unpackIfPossible,
            UUID notifyPlayerUuid,
            String actorName
    ) {
        ServerPlayer player = notifyPlayerUuid == null ? null : server.getPlayerList().getPlayer(notifyPlayerUuid);
        if (activeJobs.containsKey(schematicId)) {
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.busy", "", "", false);
            return false;
        }
        try {
            Optional<SchematicMetadata> metaOpt = targetRepo.beginRevoke(
                    schematicId, token, signature, config.requireServerSignature, adminBypass);
            if (metaOpt.isEmpty()) {
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.revoke_unavailable", "", "", false);
                return false;
            }
            SchematicMetadata meta = metaOpt.get();
            String effWorldId = (targetWorldId == null || targetWorldId.isBlank()) ? this.worldId : targetWorldId;
            boolean shouldUnpack = unpackIfPossible
                    && meta.packedCleared
                    && effWorldId.equals(meta.sourceWorldId)
                    && meta.sourceDimension != null
                    && !meta.sourceDimension.isBlank();

            if (shouldUnpack) {
                ResourceLocation dimRl = ResourceLocation.tryParse(meta.sourceDimension);
                ServerLevel targetLevel = dimRl == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimRl));
                if (targetLevel == null) {
                    targetRepo.abortRevoke(schematicId);
                    if (player != null) {
                        sendResult(player, false, "msg.keepyourbuilding.undo_dimension_missing", meta.sourceDimension, "", false);
                    }
                    return false;
                }
                if (!WorldSchematicEngine.areAllChunksLoaded(targetLevel,
                        meta.sourceMinX, meta.sourceMinZ, meta.sourceMaxX, meta.sourceMaxZ)) {
                    targetRepo.abortRevoke(schematicId);
                    if (player != null) {
                        sendResult(player, false, "msg.keepyourbuilding.chunks_unloaded", "", "", false);
                    }
                    return false;
                }
                SchematicData activeData = targetRepo.loadActiveSchematic(schematicId);
                int srcW = meta.sourceMaxX - meta.sourceMinX + 1;
                int srcH = meta.sourceMaxY - meta.sourceMinY + 1;
                int srcD = meta.sourceMaxZ - meta.sourceMinZ + 1;
                if (activeData.sizeX() != srcW || activeData.sizeY() != srcH || activeData.sizeZ() != srcD) {
                    targetRepo.abortRevoke(schematicId);
                    if (player != null) {
                        sendResult(player, false, "msg.keepyourbuilding.revoke_size_mismatch", meta.name, "", false);
                    }
                    return false;
                }
                RevokeUnpackJob job = new RevokeUnpackJob(
                        targetRepo, effWorldId, schematicId, meta.name, targetLevel,
                        new BlockPos(meta.sourceMinX, meta.sourceMinY, meta.sourceMinZ),
                        meta.packModeUsed == null ? PackOnSaveMode.FULL_CLEAR : meta.packModeUsed,
                        activeData, notifyPlayerUuid, actorName
                );
                activeJobs.put(schematicId, job);
                if (player != null) {
                    sendResult(player, true, "msg.keepyourbuilding.revoke_started", meta.name, "", false);
                }
                return true;
            }

            targetRepo.completeRevoke(schematicId, actorName, false);
            previewCache.invalidateByPrefix(schematicId);
            if (this.worldId.equals(effWorldId) && meta.sourceDimension != null) {
                broadcastLockedRegionsInDimension(meta.sourceDimension);
            }
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.revoke_complete", meta.name, "", false);
            }
            return true;
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to revoke schematic {}", schematicId, e);
            try {
                targetRepo.abortRevoke(schematicId);
            } catch (IOException ignored) {
            }
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.internal_error", e.getMessage(), "", false);
            return false;
        }
    }

    public boolean isJobActive(String schematicId) {
        return activeJobs.containsKey(schematicId);
    }

    public boolean startPlacementWithRepo(
            SchematicRepository targetRepo,
            String schematicId,
            String token,
            String signature,
            ServerLevel level,
            BlockPos origin,
            RotationStep rotation,
            MirrorMode mirror,
            boolean ignoreAir,
            UUID actorUuid,
            String actorName
    ) {
        return startPlacementWithRepo(targetRepo, this.worldId, schematicId, token, signature,
                level, origin, rotation, mirror, ignoreAir, actorUuid, actorName);
    }

    public boolean startPlacementWithRepo(
            SchematicRepository targetRepo,
            String targetWorldId,
            String schematicId,
            String token,
            String signature,
            ServerLevel level,
            BlockPos origin,
            RotationStep rotation,
            MirrorMode mirror,
            boolean ignoreAir,
            UUID actorUuid,
            String actorName
    ) {
        if (!config.allowPlacing || activeJobs.containsKey(schematicId)) {
            return false;
        }
        try {
            SchematicRepository.VerificationResult verify = targetRepo.verifyCredential(
                    schematicId, token, signature, config.requireServerSignature);
            if (!verify.valid() || verify.metadata() == null || verify.metadata().state != SchematicState.UNUSED) {
                return false;
            }
            SchematicData data = targetRepo.loadActiveSchematic(schematicId);
            SchematicTransform.IntVec3 tSize = SchematicTransform.transformedSize(data.sizeX(), data.sizeY(), data.sizeZ(), rotation);
            if (origin.getY() < level.getMinBuildHeight() || origin.getY() + tSize.y() > level.getMaxBuildHeight()) {
                return false;
            }
            if (!WorldSchematicEngine.areAllChunksLoaded(level,
                    origin.getX(), origin.getZ(),
                    origin.getX() + tSize.x() - 1, origin.getZ() + tSize.z() - 1)) {
                return false;
            }
            if (!targetRepo.beginPlacement(schematicId, token, signature, config.requireServerSignature)) {
                return false;
            }
            String effWorldId = (targetWorldId == null || targetWorldId.isBlank()) ? this.worldId : targetWorldId;
            PlacementJob job = new PlacementJob(
                    targetRepo, effWorldId, schematicId, verify.metadata().name, level, actorUuid,
                    actorName, data, origin, rotation, mirror, ignoreAir
            );
            activeJobs.put(schematicId, job);
            return true;
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to start programmatic placement for {}", schematicId, e);
            try {
                targetRepo.abortPlacement(schematicId);
            } catch (IOException ignored) {
            }
            return false;
        }
    }

    public boolean startUndoWithRepo(
            SchematicRepository targetRepo,
            String schematicId,
            String token,
            String signature,
            String actorName
    ) {
        return startUndoInternal(targetRepo, schematicId, token, signature, false, null, actorName);
    }

    private boolean startUndoInternal(
            SchematicRepository targetRepo,
            String schematicId,
            String token,
            String signature,
            boolean adminBypass,
            UUID notifyPlayerUuid,
            String actorName
    ) {
        ServerPlayer player = notifyPlayerUuid == null ? null : server.getPlayerList().getPlayer(notifyPlayerUuid);
        if (activeJobs.containsKey(schematicId)) {
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.busy", "", "", false);
            return false;
        }
        try {
            Optional<SchematicMetadata> metaOpt = targetRepo.getMetadata(schematicId);
            Optional<UndoSnapshotData> snapOpt = targetRepo.beginUndo(
                    schematicId, token, signature, config.requireServerSignature, adminBypass);
            if (snapOpt.isEmpty() || metaOpt.isEmpty()) {
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.undo_unavailable", "", "", false);
                return false;
            }
            UndoSnapshotData snap = snapOpt.get();
            ResourceLocation dimRl = ResourceLocation.tryParse(snap.dimensionId());
            ServerLevel targetLevel = dimRl == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimRl));
            if (targetLevel == null) {
                targetRepo.abortUndo(schematicId);
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.undo_dimension_missing", snap.dimensionId(), "", false);
                return false;
            }
            UndoJob job = new UndoJob(targetRepo, schematicId, metaOpt.get().name, targetLevel, notifyPlayerUuid, actorName, snap);
            activeJobs.put(schematicId, job);
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.undo_started", metaOpt.get().name, "", false);
            }
            return true;
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to start undo for {}", schematicId, e);
            try {
                targetRepo.abortUndo(schematicId);
            } catch (IOException ignored) {
            }
            if (player != null) sendResult(player, false, "msg.keepyourbuilding.internal_error", e.getMessage(), "", false);
            return false;
        }
    }

    private void sendResult(ServerPlayer player, boolean success, String key, String arg1, String arg2, boolean nonVanillaWarning) {
        KybCommon.platform().sendToPlayer(player,
                new KybPayloads.S2COperationResultPayload(success, key, arg1, arg2, nonVanillaWarning));
    }

    // ==================== OPTIMIZED BATCHED PLACEMENT JOB ====================

    private final class PlacementJob implements ActiveJob {
        private final SchematicRepository targetRepo;
        private final String targetWorldId;
        private final String schematicId;
        private final String name;
        private final ServerLevel level;
        private final UUID playerUuid;
        private final String playerName;
        private final SchematicData data;
        private final BlockPos origin;
        private final RotationStep rotation;
        private final MirrorMode mirror;
        private final boolean ignoreAir;
        private final int outSizeX;
        private final int outSizeY;
        private final int outSizeZ;

        private final BlockState[] resolvedPalette;
        private final Set<String> missingBlocks = new LinkedHashSet<>();
        private VoxelOpList pass1Solid;
        private VoxelOpList pass2Support;
        private UndoSnapshotData undoSnapshot;

        private int phase = 0;
        private int cursor = 0;
        private int skippedProtectedOrUnknown = 0;
        private int lastReportedPercent = -1;

        PlacementJob(
                SchematicRepository targetRepo, String targetWorldId, String schematicId, String name, ServerLevel level, UUID playerUuid, String playerName,
                SchematicData data, BlockPos origin, RotationStep rotation, MirrorMode mirror, boolean ignoreAir
        ) {
            this.targetRepo = targetRepo;
            this.targetWorldId = targetWorldId;
            this.schematicId = schematicId;
            this.name = name;
            this.level = level;
            this.playerUuid = playerUuid;
            this.playerName = playerName;
            this.data = data;
            this.origin = origin;
            this.rotation = rotation;
            this.mirror = mirror;
            this.ignoreAir = ignoreAir;
            SchematicTransform.IntVec3 tSize = SchematicTransform.transformedSize(data.sizeX(), data.sizeY(), data.sizeZ(), rotation);
            this.outSizeX = tSize.x();
            this.outSizeY = tSize.y();
            this.outSizeZ = tSize.z();
            this.resolvedPalette = new BlockState[data.palette().size()];
        }

        @Override
        public SchematicRepository targetRepo() {
            return targetRepo;
        }

        @Override
        public boolean tick(int budget) {
            if (phase == 0) {
                prepare();
                phase = 1;
                cursor = 0;
                return false;
            }
            if (phase == 1) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total1 = pass1Solid.size();
                while (cursor < total1 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass1Solid.x(i), oy + pass1Solid.y(i), oz + pass1Solid.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[pass1Solid.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                reportProgress();
                if (cursor >= total1) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            if (phase == 2) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total2 = pass2Support.size();
                while (cursor < total2 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass2Support.x(i), oy + pass2Support.y(i), oz + pass2Support.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[pass2Support.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                reportProgress();
                if (cursor >= total2) {
                    phase = 3;
                }
                return false;
            }

            for (BlockEntityRecord beRec : data.blockEntities()) {
                SchematicTransform.IntVec3 t = SchematicTransform.transformBlock(
                        beRec.x(), beRec.y(), beRec.z(), data.sizeX(), data.sizeZ(), mirror, rotation);
                int tIdx = (t.y() * outSizeZ + t.z()) * outSizeX + t.x();
                if (undoSnapshot.wasPlacedAt(tIdx)) {
                    BlockPos worldPos = origin.offset(t.x(), t.y(), t.z());
                    WorldSchematicEngine.applyBlockEntity(level, worldPos, beRec, data.dataVersion(), config);
                }
            }

            if (!ignoreAir) {
                WorldSchematicEngine.discardNonPlayerEntitiesInBox(level, origin, outSizeX, outSizeY, outSizeZ);
            }
            for (EntityRecord entRec : data.entities()) {
                WorldSchematicEngine.spawnEntity(
                        level, origin, data.sizeX(), data.sizeZ(),
                        entRec, data.dataVersion(), mirror, rotation, config
                );
            }

            try {
                SchematicMetadata placedMeta = targetRepo.completePlacement(schematicId, undoSnapshot, playerUuid.toString(), playerName, targetWorldId);
                String placedDim = level.dimension().location().toString();
                if (worldId.equals(targetWorldId)) {
                    broadcastLockedRegionsInDimension(placedDim);
                }
                if (worldId.equals(placedMeta.sourceWorldId)
                        && placedMeta.sourceDimension != null
                        && !placedMeta.sourceDimension.equals(placedDim)) {
                    broadcastLockedRegionsInDimension(placedMeta.sourceDimension);
                }
            } catch (IOException e) {
                KybCommon.LOGGER.error("Failed to persist placement completion for {}", schematicId, e);
            }

            ServerPlayer player = server.getPlayerList().getPlayer(playerUuid);
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.place_complete",
                        name, String.valueOf(skippedProtectedOrUnknown), false);
                if (!missingBlocks.isEmpty()) {
                    String sample = String.join(", ", missingBlocks.stream().limit(8).toList());
                    if (missingBlocks.size() > 8) {
                        sample += " (+" + (missingBlocks.size() - 8) + ")";
                    }
                    player.sendSystemMessage(
                            Component.translatable("msg.keepyourbuilding.place_missing_blocks", sample)
                                    .withStyle(ChatFormatting.RED)
                    );
                }
            }
            return true;
        }

        private void prepare() {
            List<BlockStateEntry> pal = data.palette();
            int palSize = pal.size();
            boolean[] isUnknownBlock = new boolean[palSize];
            boolean[] paletteSupportDependent = new boolean[palSize];
            for (int i = 0; i < palSize; i++) {
                int before = missingBlocks.size();
                BlockState st = WorldSchematicEngine.resolveBlockState(
                        level, pal.get(i), data.dataVersion(), mirror, rotation, missingBlocks);
                resolvedPalette[i] = st;
                if (missingBlocks.size() > before) {
                    isUnknownBlock[i] = true;
                }
                paletteSupportDependent[i] = WorldSchematicEngine.isSupportDependentPalette(st);
            }

            long now = System.currentTimeMillis();
            long deadline = config.undoWindowMillis() > 0 ? now + config.undoWindowMillis() : 0L;
            WorldSchematicEngine.PreparedPlacement prep = WorldSchematicEngine.preparePlacementSinglePass(
                    level, schematicId, data, resolvedPalette, isUnknownBlock, paletteSupportDependent,
                    origin, outSizeX, outSizeY, outSizeZ, rotation, mirror, ignoreAir,
                    protectedTargetBlocks, now, deadline, playerUuid.toString(), playerName
            );
            this.undoSnapshot = prep.undoSnapshot();
            this.pass1Solid = prep.pass1Solid();
            this.pass2Support = prep.pass2Support();
            this.skippedProtectedOrUnknown = prep.skippedProtectedOrUnknown();
        }

        private void reportProgress() {
            int total = Math.max(1, pass1Solid.size() + pass2Support.size());
            int done = (phase == 1) ? cursor : (pass1Solid.size() + cursor);
            int pct = Math.min(100, (done * 100) / total);
            if (pct >= lastReportedPercent + 20) {
                lastReportedPercent = pct;
                ServerPlayer player = server.getPlayerList().getPlayer(playerUuid);
                if (player != null) {
                    player.displayClientMessage(
                            Component.translatable("msg.keepyourbuilding.place_progress", name, pct)
                                    .withStyle(ChatFormatting.AQUA),
                            true
                    );
                }
            }
        }
    }

    // ==================== OPTIMIZED BATCHED LIVE-RECAPTURE UNDO JOB ====================

    private final class UndoJob implements ActiveJob {
        private final SchematicRepository targetRepo;
        private final String schematicId;
        private final String name;
        private final ServerLevel level;
        private final UUID notifyPlayerUuid;
        private final String actorName;
        private final UndoSnapshotData snapshot;
        private final BlockPos origin;

        private SchematicData recapturedState;
        private BlockState[] resolvedOriginalPalette;
        private VoxelOpList pass1Solid;
        private VoxelOpList pass2Support;
        private int phase = 0;
        private int cursor = 0;

        UndoJob(SchematicRepository targetRepo, String schematicId, String name, ServerLevel level, UUID notifyPlayerUuid, String actorName, UndoSnapshotData snapshot) {
            this.targetRepo = targetRepo;
            this.schematicId = schematicId;
            this.name = name;
            this.level = level;
            this.notifyPlayerUuid = notifyPlayerUuid;
            this.actorName = actorName;
            this.snapshot = snapshot;
            this.origin = new BlockPos(snapshot.originX(), snapshot.originY(), snapshot.originZ());
        }

        @Override
        public SchematicRepository targetRepo() {
            return targetRepo;
        }

        @Override
        public boolean tick(int budget) {
            if (phase == 0) {
                prepareAndRecapture();
                phase = 1;
                cursor = 0;
                return false;
            }
            if (phase == 1) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total1 = pass1Solid.size();
                while (cursor < total1 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass1Solid.x(i), oy + pass1Solid.y(i), oz + pass1Solid.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedOriginalPalette[pass1Solid.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= total1) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            if (phase == 2) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total2 = pass2Support.size();
                while (cursor < total2 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass2Support.x(i), oy + pass2Support.y(i), oz + pass2Support.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedOriginalPalette[pass2Support.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= total2) {
                    phase = 3;
                }
                return false;
            }

            for (BlockEntityRecord beRec : snapshot.originalBlockEntities()) {
                int idx = snapshot.indexOf(beRec.x(), beRec.y(), beRec.z());
                if (snapshot.wasPlacedAt(idx)) {
                    BlockPos worldPos = origin.offset(beRec.x(), beRec.y(), beRec.z());
                    WorldSchematicEngine.applyBlockEntity(level, worldPos, beRec, snapshot.dataVersion(), null);
                }
            }

            WorldSchematicEngine.discardNonPlayerEntitiesInBox(level, origin, snapshot.sizeX(), snapshot.sizeY(), snapshot.sizeZ());
            for (EntityRecord entRec : snapshot.originalEntities()) {
                WorldSchematicEngine.spawnEntity(
                        level, origin, snapshot.sizeX(), snapshot.sizeZ(),
                        entRec, snapshot.dataVersion(), MirrorMode.NONE, RotationStep.NONE, null
                );
            }

            try {
                targetRepo.completeUndo(schematicId, recapturedState, actorName);
                previewCache.invalidateByPrefix(schematicId);
                broadcastLockedRegionsInDimension(level.dimension().location().toString());
            } catch (IOException e) {
                KybCommon.LOGGER.error("Failed to commit Undo recapture for {}", schematicId, e);
            }

            ServerPlayer player = notifyPlayerUuid == null ? null : server.getPlayerList().getPlayer(notifyPlayerUuid);
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.undo_complete", name, "", false);
            }
            return true;
        }

        private void prepareAndRecapture() {
            int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
            int maxX = ox + snapshot.sizeX() - 1;
            int maxY = oy + snapshot.sizeY() - 1;
            int maxZ = oz + snapshot.sizeZ() - 1;
            int minCx = ox >> 4, maxCx = maxX >> 4;
            int minCz = oz >> 4, maxCz = maxZ >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    level.getChunk(cx, cz);
                }
            }

            BlockPos endPos = new BlockPos(maxX, maxY, maxZ);
            // STEP 1 (Anti-dupe!): Recapture CURRENT state of placed building FIRST
            WorldSchematicEngine.CaptureResult captured =
                    WorldSchematicEngine.captureRegion(level, origin, endPos, config, snapshot);
            this.recapturedState = captured.data();

            // STEP 2: Resolve original terrain palette & precompute support flags
            List<BlockStateEntry> origPal = snapshot.palette();
            int palSize = origPal.size();
            this.resolvedOriginalPalette = new BlockState[palSize];
            boolean[] paletteSupport = new boolean[palSize];
            for (int i = 0; i < palSize; i++) {
                BlockState st = WorldSchematicEngine.resolveBlockState(
                        level, origPal.get(i), snapshot.dataVersion(), MirrorMode.NONE, RotationStep.NONE, null);
                resolvedOriginalPalette[i] = st;
                paletteSupport[i] = WorldSchematicEngine.isSupportDependentPalette(st);
            }

            // STEP 3: Chunk-section scan comparing live blocks against original terrain, skipping identical non-BE voxels!
            this.pass1Solid = new VoxelOpList(Math.max(256, recapturedState.nonAirBlockCount() + 256));
            this.pass2Support = new VoxelOpList(256);

            int minSectionY = level.getMinSection();
            int maxSectionY = level.getMaxSection() - 1;
            int startSec = Math.max(minSectionY, oy >> 4);
            int endSec = Math.min(maxSectionY, maxY >> 4);
            int[] origIndices = snapshot.originalBlockIndices();

            for (int cx = minCx; cx <= maxCx; cx++) {
                int xStart = Math.max(ox, cx << 4);
                int xEnd = Math.min(maxX, (cx << 4) + 15);
                for (int cz = minCz; cz <= maxCz; cz++) {
                    int zStart = Math.max(oz, cz << 4);
                    int zEnd = Math.min(maxZ, (cz << 4) + 15);
                    LevelChunk chunk = level.getChunk(cx, cz);

                    for (int secY = startSec; secY <= endSec; secY++) {
                        LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(secY));
                        boolean secAir = section.hasOnlyAir();
                        int yStart = Math.max(oy, secY << 4);
                        int yEnd = Math.min(maxY, (secY << 4) + 15);
                        for (int wy = yStart; wy <= yEnd; wy++) {
                            int ly = wy & 15;
                            int ry = wy - oy;
                            int yBase = ry * snapshot.sizeZ();
                            for (int wz = zStart; wz <= zEnd; wz++) {
                                int lz = wz & 15;
                                int rz = wz - oz;
                                int rowBase = (yBase + rz) * snapshot.sizeX();
                                for (int wx = xStart; wx <= xEnd; wx++) {
                                    int rx = wx - ox;
                                    int idx = rowBase + rx;
                                    if (!snapshot.wasPlacedAt(idx)) {
                                        continue;
                                    }
                                    int pIdx = origIndices[idx];
                                    BlockState restoreState = resolvedOriginalPalette[pIdx];
                                    BlockState liveState = secAir
                                            ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                                            : section.getBlockState(wx & 15, ly, lz);
                                    if (liveState == restoreState && !liveState.hasBlockEntity()) {
                                        continue;
                                    }
                                    if (paletteSupport[pIdx]) {
                                        pass2Support.add(rx, ry, rz, pIdx);
                                    } else {
                                        pass1Solid.add(rx, ry, rz, pIdx);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ==================== OPTIMIZED BATCHED PACK-ON-SAVE CLEAR JOB ====================

    private final class PackClearJob implements ActiveJob {
        private final SchematicRepository targetRepo;
        private final String schematicId;
        private final ServerLevel level;
        private final BlockPos origin;
        private final SchematicData data;
        private final UUID notifyPlayerUuid;

        private VoxelOpList pass1Support;
        private VoxelOpList pass2Solid;
        private int phase = 0;
        private int cursor = 0;

        PackClearJob(SchematicRepository targetRepo, String schematicId, ServerLevel level, BlockPos origin, SchematicData data, UUID notifyPlayerUuid) {
            this.targetRepo = targetRepo;
            this.schematicId = schematicId;
            this.level = level;
            this.origin = origin;
            this.data = data;
            this.notifyPlayerUuid = notifyPlayerUuid;
        }

        @Override
        public SchematicRepository targetRepo() {
            return targetRepo;
        }

        @Override
        public boolean tick(int budget) {
            if (phase == 0) {
                prepare();
                phase = 1;
                cursor = 0;
                return false;
            }
            if (phase == 1) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total1 = pass1Support.size();
                while (cursor < total1 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass1Support.x(i), oy + pass1Support.y(i), oz + pass1Support.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= total1) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            int processed = 0;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
            int total2 = pass2Solid.size();
            while (cursor < total2 && processed < budget) {
                int i = cursor++;
                pos.set(ox + pass2Solid.x(i), oy + pass2Solid.y(i), oz + pass2Solid.z(i));
                WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), WorldSchematicEngine.PLACE_FLAGS);
                processed++;
            }
            return cursor >= total2;
        }

        private void prepare() {
            Set<Block> blacklisted = WorldSchematicEngine.resolveBlockIdentitySet(config.blacklistedBlockSet);
            int est = Math.max(64, data.nonAirBlockCount());
            this.pass1Support = new VoxelOpList(Math.max(64, est / 4));
            this.pass2Solid = new VoxelOpList(est);

            int sx = data.sizeX(), sy = data.sizeY(), sz = data.sizeZ();
            int[] indices = data.blockIndices();
            int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int y = 0; y < sy; y++) {
                int yBase = y * sz;
                for (int z = 0; z < sz; z++) {
                    int rowBase = (yBase + z) * sx;
                    for (int x = 0; x < sx; x++) {
                        // Only non-zero captured voxels (air and blacklisted blocks are already 0!)
                        if (indices[rowBase + x] == 0) {
                            continue;
                        }
                        pos.set(ox + x, oy + y, oz + z);
                        BlockState live = level.getBlockState(pos);
                        if (live.isAir() || blacklisted.contains(live.getBlock())) {
                            continue;
                        }
                        if (WorldSchematicEngine.isSupportDependentPalette(live)) {
                            pass1Support.add(x, y, z, 0);
                        } else {
                            pass2Solid.add(x, y, z, 0);
                        }
                    }
                }
            }
        }
    }

    // ==================== OPTIMIZED BATCHED REVOKE-AND-UNPACK JOB ====================

    private final class RevokeUnpackJob implements ActiveJob {
        private final SchematicRepository targetRepo;
        private final String targetWorldId;
        private final String schematicId;
        private final String name;
        private final ServerLevel level;
        private final BlockPos origin;
        private final PackOnSaveMode packModeUsed;
        private final SchematicData data;
        private final UUID notifyPlayerUuid;
        private final String actorName;

        private BlockState[] resolvedPalette;
        private VoxelOpList pass1Solid;
        private VoxelOpList pass2Support;
        private int phase = 0;
        private int cursor = 0;

        RevokeUnpackJob(
                SchematicRepository targetRepo,
                String targetWorldId,
                String schematicId,
                String name,
                ServerLevel level,
                BlockPos origin,
                PackOnSaveMode packModeUsed,
                SchematicData data,
                UUID notifyPlayerUuid,
                String actorName
        ) {
            this.targetRepo = targetRepo;
            this.targetWorldId = targetWorldId;
            this.schematicId = schematicId;
            this.name = name;
            this.level = level;
            this.origin = origin;
            this.packModeUsed = packModeUsed;
            this.data = data;
            this.notifyPlayerUuid = notifyPlayerUuid;
            this.actorName = actorName;
        }

        @Override
        public SchematicRepository targetRepo() {
            return targetRepo;
        }

        @Override
        public boolean tick(int budget) {
            if (phase == 0) {
                prepare();
                phase = (packModeUsed == PackOnSaveMode.FULL_CLEAR) ? 1 : 3;
                cursor = 0;
                return false;
            }
            if (phase == 1) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total1 = pass1Solid.size();
                while (cursor < total1 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass1Solid.x(i), oy + pass1Solid.y(i), oz + pass1Solid.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[pass1Solid.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= total1) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            if (phase == 2) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
                int total2 = pass2Support.size();
                while (cursor < total2 && processed < budget) {
                    int i = cursor++;
                    pos.set(ox + pass2Support.x(i), oy + pass2Support.y(i), oz + pass2Support.z(i));
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[pass2Support.paletteIndex(i)], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= total2) {
                    phase = 3;
                }
                return false;
            }

            // Restore BlockEntity NBT and Entities at original coordinates (ignoreAir = true preserves untouched surroundings)
            for (BlockEntityRecord beRec : data.blockEntities()) {
                BlockPos worldPos = origin.offset(beRec.x(), beRec.y(), beRec.z());
                if (!protectedTargetBlocks.contains(level.getBlockState(worldPos).getBlock())) {
                    WorldSchematicEngine.applyBlockEntity(level, worldPos, beRec, data.dataVersion(), null);
                }
            }
            for (EntityRecord entRec : data.entities()) {
                WorldSchematicEngine.spawnEntity(
                        level, origin, data.sizeX(), data.sizeZ(),
                        entRec, data.dataVersion(), MirrorMode.NONE, RotationStep.NONE, null
                );
            }

            try {
                targetRepo.completeRevoke(schematicId, actorName, true);
                previewCache.invalidateByPrefix(schematicId);
                if (worldId.equals(targetWorldId)) {
                    broadcastLockedRegionsInDimension(level.dimension().location().toString());
                }
            } catch (IOException e) {
                KybCommon.LOGGER.error("Failed to persist revoke completion for {}", schematicId, e);
            }

            ServerPlayer player = notifyPlayerUuid == null ? null : server.getPlayerList().getPlayer(notifyPlayerUuid);
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.revoke_unpack_complete", name, "", false);
            }
            return true;
        }

        private void prepare() {
            if (packModeUsed != PackOnSaveMode.FULL_CLEAR) {
                this.pass1Solid = new VoxelOpList(0);
                this.pass2Support = new VoxelOpList(0);
                return;
            }
            List<BlockStateEntry> pal = data.palette();
            int palSize = pal.size();
            this.resolvedPalette = new BlockState[palSize];
            boolean[] isUnknown = new boolean[palSize];
            boolean[] isAir = new boolean[palSize];
            boolean[] isSupport = new boolean[palSize];
            Set<String> missing = new LinkedHashSet<>();
            for (int i = 0; i < palSize; i++) {
                isAir[i] = pal.get(i).isAir();
                int before = missing.size();
                BlockState st = WorldSchematicEngine.resolveBlockState(
                        level, pal.get(i), data.dataVersion(), MirrorMode.NONE, RotationStep.NONE, missing);
                resolvedPalette[i] = st;
                isUnknown[i] = missing.size() > before;
                isSupport[i] = WorldSchematicEngine.isSupportDependentPalette(st);
            }

            int est = Math.max(64, data.nonAirBlockCount());
            this.pass1Solid = new VoxelOpList(est);
            this.pass2Support = new VoxelOpList(Math.max(64, est / 4));

            int sx = data.sizeX(), sy = data.sizeY(), sz = data.sizeZ();
            int[] indices = data.blockIndices();
            int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int y = 0; y < sy; y++) {
                int yBase = y * sz;
                for (int z = 0; z < sz; z++) {
                    int rowBase = (yBase + z) * sx;
                    for (int x = 0; x < sx; x++) {
                        int pIdx = indices[rowBase + x];
                        if (isAir[pIdx] || isUnknown[pIdx]) {
                            continue;
                        }
                        pos.set(ox + x, oy + y, oz + z);
                        BlockState existing = level.getBlockState(pos);
                        if (protectedTargetBlocks.contains(existing.getBlock())) {
                            continue;
                        }
                        BlockState targetState = resolvedPalette[pIdx];
                        if (targetState == existing && !existing.hasBlockEntity()) {
                            continue;
                        }
                        if (isSupport[pIdx]) {
                            pass2Support.add(x, y, z, pIdx);
                        } else {
                            pass1Solid.add(x, y, z, pIdx);
                        }
                    }
                }
            }
        }
    }
}
