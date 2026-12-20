package com.keepyourbuilding.server;

import com.keepyourbuilding.KybCommon;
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
import com.keepyourbuilding.core.net.ChunkedTransfer;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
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
    private ServerConfig config;
    private SchematicRepository repository;

    private final Map<String, ActiveJob> activeJobs = new ConcurrentHashMap<>();

    private interface ActiveJob {
        boolean tick(int budget);
    }

    private KybServerManager(MinecraftServer server) throws IOException {
        this.server = server;
        this.configFile = KybCommon.platform().getConfigDir().resolve(KybCommon.MOD_ID).resolve("server.json");
        this.config = ServerConfig.loadOrCreate(this.configFile);
        Path storageRoot = this.config.resolveStoragePath(KybCommon.platform().getServerRootDir(server));
        this.repository = new SchematicRepository(storageRoot);
        KybCommon.LOGGER.info("KeepYourBuilding initialized. Storage folder: {}", storageRoot);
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

    public synchronized void reloadConfig() throws IOException {
        this.config = ServerConfig.loadOrCreate(this.configFile);
        Path newRoot = this.config.resolveStoragePath(KybCommon.platform().getServerRootDir(server));
        if (!newRoot.equals(this.repository.storageRoot())) {
            this.repository = new SchematicRepository(newRoot);
        } else {
            this.repository.rebuildIndexAndRecoverTransientStates();
        }
    }

    public synchronized void saveConfig() throws IOException {
        this.config.save(this.configFile);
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
                    repository.abortPlacement(entry.getKey());
                    repository.abortUndo(entry.getKey());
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

        try {
            if (config.maxSchematicsPerPlayer > 0) {
                int currentCount = repository.countByCreator(player.getStringUUID());
                if (currentCount >= config.maxSchematicsPerPlayer) {
                    sendResult(player, false, "msg.keepyourbuilding.limit_reached",
                            String.valueOf(config.maxSchematicsPerPlayer), "", false);
                    return;
                }
            }

            WorldSchematicEngine.CaptureResult captured = WorldSchematicEngine.captureRegion(level, p1, p2, config, null);
            SchematicRepository.SaveResult saved = repository.saveNewSchematic(
                    payload.name(),
                    player.getStringUUID(),
                    player.getGameProfile().getName(),
                    captured.data()
            );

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
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to save schematic for {}", player.getGameProfile().getName(), e);
            sendResult(player, false, "msg.keepyourbuilding.save_failed", e.getMessage(), "", false);
        }
    }

    public void handleQueryCredentials(ServerPlayer player, KybPayloads.C2SQueryCredentialsPayload payload) {
        long now = System.currentTimeMillis();
        List<KybPayloads.SchematicStatusView> views = new ArrayList<>(payload.entries().size());
        for (KybPayloads.CredentialCheckEntry entry : payload.entries()) {
            try {
                SchematicRepository.VerificationResult res = repository.verifyCredential(
                        entry.schematicId(), entry.token(), entry.signature(), config.requireServerSignature);
                if (!res.valid() || res.metadata() == null) {
                    views.add(new KybPayloads.SchematicStatusView(
                            entry.schematicId(), "", "",
                            "not_found".equals(res.reason()) ? "NOT_FOUND" : "INVALID",
                            0, 0, 0, false, 0, false, false, 0L, "", 0, 0, 0
                    ));
                } else {
                    SchematicMetadata m = res.metadata();
                    boolean undoable = res.undoSnapshotPresent() && m.isUndoWindowOpen(now);
                    views.add(new KybPayloads.SchematicStatusView(
                            m.id, m.name, m.creatorName, m.state.name(),
                            m.sizeX, m.sizeY, m.sizeZ,
                            m.hasNonVanillaBlocks, m.nonVanillaBlockCount,
                            m.hasActiveRevision, undoable, m.undoDeadline,
                            m.lastPlacedDimension == null ? "" : m.lastPlacedDimension,
                            m.lastPlacedX, m.lastPlacedY, m.lastPlacedZ
                    ));
                }
            } catch (IOException e) {
                views.add(new KybPayloads.SchematicStatusView(
                        entry.schematicId(), "", "", "INVALID",
                        0, 0, 0, false, 0, false, false, 0L, "", 0, 0, 0
                ));
            }
        }
        KybCommon.platform().sendToPlayer(player, new KybPayloads.S2CCredentialStatusListPayload(
                config.allowSaving, config.allowPlacing,
                config.maxSizeX, config.maxSizeY, config.maxSizeZ,
                views
        ));
    }

    public void handleRequestPreview(ServerPlayer player, KybPayloads.C2SRequestPreviewPayload payload) {
        try {
            SchematicRepository.VerificationResult res = repository.verifyCredential(
                    payload.schematicId(), payload.token(), payload.signature(), config.requireServerSignature);
            if (!res.valid()) {
                sendResult(player, false, "msg.keepyourbuilding.credential_invalid", "", "", false);
                return;
            }
            SchematicData data = repository.loadActiveSchematic(payload.schematicId());
            byte[] previewBytes = SchematicCodec.encodePreviewOnly(data);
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

            // Atomic single-use reservation!
            if (!repository.beginPlacement(payload.schematicId(), payload.token(), payload.signature(), config.requireServerSignature)) {
                sendResult(player, false, "msg.keepyourbuilding.already_used", "", "", false);
                return;
            }

            PlacementJob job = new PlacementJob(
                    payload.schematicId(), verify.metadata().name, level, player.getUUID(),
                    player.getGameProfile().getName(), data, origin, rotation, mirror, payload.ignoreAir()
            );
            activeJobs.put(payload.schematicId(), job);
            sendResult(player, true, "msg.keepyourbuilding.place_started",
                    verify.metadata().name, String.valueOf(data.volume()), false);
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
        startUndoInternal(payload.schematicId(), payload.token(), payload.signature(), false, player.getUUID(), player.getGameProfile().getName());
    }

    public boolean adminForceUndo(String schematicId, ServerPlayer requesterOrNull, String actorName) {
        return startUndoInternal(schematicId, "", "", true,
                requesterOrNull == null ? null : requesterOrNull.getUUID(), actorName);
    }

    private boolean startUndoInternal(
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
            Optional<SchematicMetadata> metaOpt = repository.getMetadata(schematicId);
            Optional<UndoSnapshotData> snapOpt = repository.beginUndo(
                    schematicId, token, signature, config.requireServerSignature, adminBypass);
            if (snapOpt.isEmpty() || metaOpt.isEmpty()) {
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.undo_unavailable", "", "", false);
                return false;
            }
            UndoSnapshotData snap = snapOpt.get();
            ResourceLocation dimRl = ResourceLocation.tryParse(snap.dimensionId());
            ServerLevel targetLevel = dimRl == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimRl));
            if (targetLevel == null) {
                repository.abortUndo(schematicId);
                if (player != null) sendResult(player, false, "msg.keepyourbuilding.undo_dimension_missing", snap.dimensionId(), "", false);
                return false;
            }
            // Force-load chunks temporarily if needed so 7-day undo works from anywhere!
            UndoJob job = new UndoJob(schematicId, metaOpt.get().name, targetLevel, notifyPlayerUuid, actorName, snap);
            activeJobs.put(schematicId, job);
            if (player != null) {
                sendResult(player, true, "msg.keepyourbuilding.undo_started", metaOpt.get().name, "", false);
            }
            return true;
        } catch (Exception e) {
            KybCommon.LOGGER.error("Failed to start undo for {}", schematicId, e);
            try {
                repository.abortUndo(schematicId);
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

    // ==================== BATCHED PLACEMENT JOB ====================

    private final class PlacementJob implements ActiveJob {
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
        private final List<int[]> pass1Solid = new ArrayList<>();
        private final List<int[]> pass2Support = new ArrayList<>();
        private UndoSnapshotData undoSnapshot;

        private int phase = 0; // 0=prepare, 1=pass1, 2=pass2, 3=blockEntities+entities+finish
        private int cursor = 0;
        private int skippedProtectedOrUnknown = 0;
        private int lastReportedPercent = -1;

        PlacementJob(
                String schematicId, String name, ServerLevel level, UUID playerUuid, String playerName,
                SchematicData data, BlockPos origin, RotationStep rotation, MirrorMode mirror, boolean ignoreAir
        ) {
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
                while (cursor < pass1Solid.size() && processed < budget) {
                    int[] op = pass1Solid.get(cursor++);
                    pos.set(origin.getX() + op[0], origin.getY() + op[1], origin.getZ() + op[2]);
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[op[3]], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                reportProgress();
                if (cursor >= pass1Solid.size()) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            if (phase == 2) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                while (cursor < pass2Support.size() && processed < budget) {
                    int[] op = pass2Support.get(cursor++);
                    pos.set(origin.getX() + op[0], origin.getY() + op[1], origin.getZ() + op[2]);
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedPalette[op[3]], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                reportProgress();
                if (cursor >= pass2Support.size()) {
                    phase = 3;
                }
                return false;
            }

            // Phase 3: Apply BlockEntity NBT, Spawn Entities, Persist Undo Snapshot & Mark USED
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
                repository.completePlacement(schematicId, undoSnapshot, playerUuid.toString(), playerName);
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
            boolean[] isUnknownBlock = new boolean[pal.size()];
            for (int i = 0; i < pal.size(); i++) {
                int before = missingBlocks.size();
                resolvedPalette[i] = WorldSchematicEngine.resolveBlockState(
                        level, pal.get(i), data.dataVersion(), mirror, rotation, missingBlocks);
                if (missingBlocks.size() > before) {
                    isUnknownBlock[i] = true;
                }
            }

            int outVolume = outSizeX * outSizeY * outSizeZ;
            byte[] placedMask = new byte[(outVolume + 7) >>> 3];
            BlockPos.MutableBlockPos cursorPos = new BlockPos.MutableBlockPos();

            for (int y = 0; y < data.sizeY(); y++) {
                for (int z = 0; z < data.sizeZ(); z++) {
                    for (int x = 0; x < data.sizeX(); x++) {
                        int srcIdx = data.indexOf(x, y, z);
                        int pIdx = data.blockIndices()[srcIdx];
                        BlockStateEntry srcEntry = pal.get(pIdx);
                        if (ignoreAir && srcEntry.isAir()) {
                            continue;
                        }
                        SchematicTransform.IntVec3 t = SchematicTransform.transformBlock(
                                x, y, z, data.sizeX(), data.sizeZ(), mirror, rotation);
                        cursorPos.set(origin.getX() + t.x(), origin.getY() + t.y(), origin.getZ() + t.z());

                        BlockState existing = level.getBlockState(cursorPos);
                        String existingId = WorldSchematicEngine.toBlockStateEntry(existing).blockId();
                        if (config.protectedTargetBlockSet.contains(existingId)) {
                            skippedProtectedOrUnknown++;
                            continue;
                        }
                        if (isUnknownBlock[pIdx]) {
                            skippedProtectedOrUnknown++;
                            if (ignoreAir) {
                                continue;
                            }
                        }

                        int dstIdx = (t.y() * outSizeZ + t.z()) * outSizeX + t.x();
                        UndoSnapshotData.setBit(placedMask, dstIdx);

                        BlockState targetState = resolvedPalette[pIdx];
                        if (WorldSchematicEngine.isSupportDependent(targetState, level, cursorPos)) {
                            pass2Support.add(new int[]{t.x(), t.y(), t.z(), pIdx});
                        } else {
                            pass1Solid.add(new int[]{t.x(), t.y(), t.z(), pIdx});
                        }
                    }
                }
            }

            long now = System.currentTimeMillis();
            long deadline = config.undoWindowMillis() > 0 ? now + config.undoWindowMillis() : 0L;
            this.undoSnapshot = WorldSchematicEngine.captureOriginalTerrainForUndo(
                    level, schematicId, origin, outSizeX, outSizeY, outSizeZ,
                    rotation, mirror, ignoreAir, placedMask, now, deadline,
                    playerUuid.toString(), playerName
            );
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

    // ==================== BATCHED LIVE-RECAPTURE UNDO JOB ====================

    private final class UndoJob implements ActiveJob {
        private final String schematicId;
        private final String name;
        private final ServerLevel level;
        private final UUID notifyPlayerUuid;
        private final String actorName;
        private final UndoSnapshotData snapshot;
        private final BlockPos origin;

        private SchematicData recapturedState;
        private BlockState[] resolvedOriginalPalette;
        private final List<int[]> pass1Solid = new ArrayList<>();
        private final List<int[]> pass2Support = new ArrayList<>();
        private int phase = 0; // 0=recapture+prepare, 1=pass1, 2=pass2, 3=restore BE+entities+commit
        private int cursor = 0;

        UndoJob(String schematicId, String name, ServerLevel level, UUID notifyPlayerUuid, String actorName, UndoSnapshotData snapshot) {
            this.schematicId = schematicId;
            this.name = name;
            this.level = level;
            this.notifyPlayerUuid = notifyPlayerUuid;
            this.actorName = actorName;
            this.snapshot = snapshot;
            this.origin = new BlockPos(snapshot.originX(), snapshot.originY(), snapshot.originZ());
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
                while (cursor < pass1Solid.size() && processed < budget) {
                    int[] op = pass1Solid.get(cursor++);
                    pos.set(origin.getX() + op[0], origin.getY() + op[1], origin.getZ() + op[2]);
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedOriginalPalette[op[3]], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= pass1Solid.size()) {
                    phase = 2;
                    cursor = 0;
                }
                return false;
            }
            if (phase == 2) {
                int processed = 0;
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                while (cursor < pass2Support.size() && processed < budget) {
                    int[] op = pass2Support.get(cursor++);
                    pos.set(origin.getX() + op[0], origin.getY() + op[1], origin.getZ() + op[2]);
                    WorldSchematicEngine.clearBlockEntitySafely(level, pos);
                    level.setBlock(pos, resolvedOriginalPalette[op[3]], WorldSchematicEngine.PLACE_FLAGS);
                    processed++;
                }
                if (cursor >= pass2Support.size()) {
                    phase = 3;
                }
                return false;
            }

            // Phase 3: Restore original terrain BlockEntities & Entities, then commit recaptured active.kyb
            for (BlockEntityRecord beRec : snapshot.originalBlockEntities()) {
                int idx = snapshot.indexOf(beRec.x(), beRec.y(), beRec.z());
                if (snapshot.wasPlacedAt(idx)) {
                    BlockPos worldPos = origin.offset(beRec.x(), beRec.y(), beRec.z());
                    WorldSchematicEngine.applyBlockEntity(level, worldPos, beRec, snapshot.dataVersion(), null);
                }
            }

            // Discard live entities that were just recaptured into active.kyb so they cannot dupe!
            WorldSchematicEngine.discardNonPlayerEntitiesInBox(level, origin, snapshot.sizeX(), snapshot.sizeY(), snapshot.sizeZ());
            for (EntityRecord entRec : snapshot.originalEntities()) {
                WorldSchematicEngine.spawnEntity(
                        level, origin, snapshot.sizeX(), snapshot.sizeZ(),
                        entRec, snapshot.dataVersion(), MirrorMode.NONE, RotationStep.NONE, null
                );
            }

            try {
                repository.completeUndo(schematicId, recapturedState, actorName);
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
            // Ensure chunks in target region are loaded before recapturing & restoring
            int minCx = origin.getX() >> 4;
            int maxCx = (origin.getX() + snapshot.sizeX() - 1) >> 4;
            int minCz = origin.getZ() >> 4;
            int maxCz = (origin.getZ() + snapshot.sizeZ() - 1) >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    level.getChunk(cx, cz);
                }
            }

            BlockPos endPos = origin.offset(snapshot.sizeX() - 1, snapshot.sizeY() - 1, snapshot.sizeZ() - 1);
            // STEP 1 (Anti-dupe!): Recapture CURRENT state of the placed building FIRST
            WorldSchematicEngine.CaptureResult captured =
                    WorldSchematicEngine.captureRegion(level, origin, endPos, config, snapshot);
            this.recapturedState = captured.data();

            // STEP 2: Resolve original terrain palette for restoration
            List<BlockStateEntry> origPal = snapshot.palette();
            this.resolvedOriginalPalette = new BlockState[origPal.size()];
            for (int i = 0; i < origPal.size(); i++) {
                resolvedOriginalPalette[i] = WorldSchematicEngine.resolveBlockState(
                        level, origPal.get(i), snapshot.dataVersion(), MirrorMode.NONE, RotationStep.NONE, null);
            }

            BlockPos.MutableBlockPos cursorPos = new BlockPos.MutableBlockPos();
            for (int y = 0; y < snapshot.sizeY(); y++) {
                for (int z = 0; z < snapshot.sizeZ(); z++) {
                    for (int x = 0; x < snapshot.sizeX(); x++) {
                        int idx = snapshot.indexOf(x, y, z);
                        if (!snapshot.wasPlacedAt(idx)) {
                            continue;
                        }
                        int pIdx = snapshot.originalBlockIndices()[idx];
                        cursorPos.set(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
                        BlockState restoreState = resolvedOriginalPalette[pIdx];
                        if (WorldSchematicEngine.isSupportDependent(restoreState, level, cursorPos)) {
                            pass2Support.add(new int[]{x, y, z, pIdx});
                        } else {
                            pass1Solid.add(new int[]{x, y, z, pIdx});
                        }
                    }
                }
            }
        }
    }
}
