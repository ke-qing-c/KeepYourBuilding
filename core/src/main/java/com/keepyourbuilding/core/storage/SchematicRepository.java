package com.keepyourbuilding.core.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.CredentialCrypto;
import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.io.UndoSnapshotCodec;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.UndoSnapshotData;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Thread-safe, write-through cached atomic server-side schematic archive repository.
 * Metadata and undo-snapshot presence are cached in memory for zero-disk-I/O queries and credential checks,
 * while all mutations are durably persisted atomically to disk.
 */
public final class SchematicRepository {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String ORIGINAL_FILE = "original.kyb";
    private static final String ACTIVE_FILE = "active.kyb";
    private static final String META_FILE = "meta.json";

    private final Path storageRoot;
    private final Path schematicsDir;
    private final Path undoDir;
    private final Path auditLogFile;
    private final SecretKeySpec serverHmacKey;

    private final Map<String, Path> idToDirIndex = new ConcurrentHashMap<>();
    private final Map<String, SchematicMetadata> metadataCache = new ConcurrentHashMap<>();
    private final Set<String> undoPresentSet = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final Object regionLock = new Object();

    public record SaveResult(SchematicMetadata metadata, ClientCredential credential, String encodedEnvelope) {
    }

    public record VerificationResult(boolean valid, String reason, SchematicMetadata metadata, boolean undoSnapshotPresent) {
    }

    public SchematicRepository(Path storageRoot) throws IOException {
        this.storageRoot = storageRoot.toAbsolutePath().normalize();
        this.schematicsDir = this.storageRoot.resolve("schematics");
        this.undoDir = this.storageRoot.resolve("undo");
        this.auditLogFile = this.storageRoot.resolve("audit.log");
        Files.createDirectories(this.schematicsDir);
        Files.createDirectories(this.undoDir);
        byte[] serverSecret = CredentialCrypto.loadOrCreateServerSecret(this.storageRoot.resolve("server_secret.key"));
        this.serverHmacKey = CredentialCrypto.createServerHmacKey(serverSecret);
        rebuildIndexAndRecoverTransientStates();
    }

    public Path storageRoot() {
        return storageRoot;
    }

    private Object lockFor(String schematicId) {
        return locks.computeIfAbsent(schematicId, k -> new Object());
    }

    public synchronized void rebuildIndexAndRecoverTransientStates() throws IOException {
        idToDirIndex.clear();
        metadataCache.clear();
        undoPresentSet.clear();

        if (Files.exists(undoDir)) {
            try (Stream<Path> undoFiles = Files.list(undoDir)) {
                undoFiles.filter(Files::isRegularFile).forEach(p -> {
                    String fn = p.getFileName().toString();
                    if (fn.endsWith(".kybundo")) {
                        undoPresentSet.add(fn.substring(0, fn.length() - ".kybundo".length()));
                    }
                });
            }
        }

        if (!Files.exists(schematicsDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(schematicsDir, 3)) {
            List<Path> metaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> META_FILE.equals(p.getFileName().toString()))
                    .toList();
            for (Path metaFile : metaFiles) {
                try {
                    SchematicMetadata meta = readMetadataFile(metaFile);
                    if (meta == null || meta.id == null || meta.id.isBlank()) {
                        continue;
                    }
                    Path dir = metaFile.getParent();
                    idToDirIndex.put(meta.id, dir);

                    if (meta.state == SchematicState.PLACING || meta.state == SchematicState.UNDOING) {
                        meta.state = undoPresentSet.contains(meta.id) ? SchematicState.USED : SchematicState.UNUSED;
                        writeMetadataAtomic(dir, meta);
                    } else if (meta.state == SchematicState.REVOKING) {
                        meta.state = SchematicState.UNUSED;
                        writeMetadataAtomic(dir, meta);
                    }
                    metadataCache.put(meta.id, meta.copy());
                } catch (IOException ignored) {
                }
            }
        }
    }

    public int countByCreator(String creatorUuid) {
        int count = 0;
        for (SchematicMetadata meta : metadataCache.values()) {
            if (creatorUuid.equals(meta.creatorUuid) && meta.state != SchematicState.REVOKED) {
                count++;
            }
        }
        return count;
    }

    public List<SchematicMetadata> listAllMetadata() {
        List<SchematicMetadata> result = new ArrayList<>(metadataCache.size());
        for (SchematicMetadata meta : metadataCache.values()) {
            result.add(meta.copy());
        }
        result.sort(Comparator.comparingLong((SchematicMetadata m) -> m.createdAt).reversed());
        return result;
    }

    public Optional<SchematicMetadata> getMetadata(String schematicId) {
        SchematicMetadata cached = metadataCache.get(schematicId);
        return cached == null ? Optional.empty() : Optional.of(cached.copy());
    }

    public Optional<LockedRegion> findOverlappingRegion(
            String worldId,
            String dimensionId,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            long nowMillis
    ) {
        if (worldId == null || worldId.isBlank() || dimensionId == null || dimensionId.isBlank()) {
            return Optional.empty();
        }
        for (SchematicMetadata meta : metadataCache.values()) {
            if (meta.state == SchematicState.REVOKED) {
                continue;
            }
            if (meta.sourceRegionLocked && worldId.equals(meta.sourceWorldId) && dimensionId.equals(meta.sourceDimension)) {
                if (meta.sourceMinX <= maxX && meta.sourceMaxX >= minX
                        && meta.sourceMinY <= maxY && meta.sourceMaxY >= minY
                        && meta.sourceMinZ <= maxZ && meta.sourceMaxZ >= minZ) {
                    return Optional.of(new LockedRegion(
                            meta.id, meta.name, meta.creatorName, meta.sourceWorldId, meta.sourceDimension,
                            meta.sourceMinX, meta.sourceMinY, meta.sourceMinZ,
                            meta.sourceMaxX, meta.sourceMaxY, meta.sourceMaxZ,
                            LockedRegion.Kind.SAVED_SOURCE
                    ));
                }
            }
            if (meta.isUndoWindowOpen(nowMillis)
                    && undoPresentSet.contains(meta.id)
                    && worldId.equals(meta.lastPlacedWorldId)
                    && dimensionId.equals(meta.lastPlacedDimension)
                    && meta.lastPlacedSizeX > 0 && meta.lastPlacedSizeY > 0 && meta.lastPlacedSizeZ > 0) {
                int pMaxX = meta.lastPlacedX + meta.lastPlacedSizeX - 1;
                int pMaxY = meta.lastPlacedY + meta.lastPlacedSizeY - 1;
                int pMaxZ = meta.lastPlacedZ + meta.lastPlacedSizeZ - 1;
                if (meta.lastPlacedX <= maxX && pMaxX >= minX
                        && meta.lastPlacedY <= maxY && pMaxY >= minY
                        && meta.lastPlacedZ <= maxZ && pMaxZ >= minZ) {
                    return Optional.of(new LockedRegion(
                            meta.id, meta.name, meta.lastPlacedByName, meta.lastPlacedWorldId, meta.lastPlacedDimension,
                            meta.lastPlacedX, meta.lastPlacedY, meta.lastPlacedZ,
                            pMaxX, pMaxY, pMaxZ,
                            LockedRegion.Kind.ACTIVE_UNDO
                    ));
                }
            }
        }
        return Optional.empty();
    }

    public List<LockedRegion> findAllOverlappingRegions(
            String worldId,
            String dimensionId,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            long nowMillis
    ) {
        if (worldId == null || worldId.isBlank() || dimensionId == null || dimensionId.isBlank()) {
            return List.of();
        }
        List<LockedRegion> out = new ArrayList<>();
        for (SchematicMetadata meta : metadataCache.values()) {
            if (meta.state == SchematicState.REVOKED) {
                continue;
            }
            if (meta.sourceRegionLocked && worldId.equals(meta.sourceWorldId) && dimensionId.equals(meta.sourceDimension)) {
                if (meta.sourceMinX <= maxX && meta.sourceMaxX >= minX
                        && meta.sourceMinY <= maxY && meta.sourceMaxY >= minY
                        && meta.sourceMinZ <= maxZ && meta.sourceMaxZ >= minZ) {
                    out.add(new LockedRegion(
                            meta.id, meta.name, meta.creatorName, meta.sourceWorldId, meta.sourceDimension,
                            meta.sourceMinX, meta.sourceMinY, meta.sourceMinZ,
                            meta.sourceMaxX, meta.sourceMaxY, meta.sourceMaxZ,
                            LockedRegion.Kind.SAVED_SOURCE
                    ));
                }
            }
            if (meta.isUndoWindowOpen(nowMillis)
                    && undoPresentSet.contains(meta.id)
                    && worldId.equals(meta.lastPlacedWorldId)
                    && dimensionId.equals(meta.lastPlacedDimension)
                    && meta.lastPlacedSizeX > 0 && meta.lastPlacedSizeY > 0 && meta.lastPlacedSizeZ > 0) {
                int pMaxX = meta.lastPlacedX + meta.lastPlacedSizeX - 1;
                int pMaxY = meta.lastPlacedY + meta.lastPlacedSizeY - 1;
                int pMaxZ = meta.lastPlacedZ + meta.lastPlacedSizeZ - 1;
                if (meta.lastPlacedX <= maxX && pMaxX >= minX
                        && meta.lastPlacedY <= maxY && pMaxY >= minY
                        && meta.lastPlacedZ <= maxZ && pMaxZ >= minZ) {
                    out.add(new LockedRegion(
                            meta.id, meta.name, meta.lastPlacedByName, meta.lastPlacedWorldId, meta.lastPlacedDimension,
                            meta.lastPlacedX, meta.lastPlacedY, meta.lastPlacedZ,
                            pMaxX, pMaxY, pMaxZ,
                            LockedRegion.Kind.ACTIVE_UNDO
                    ));
                }
            }
        }
        return out;
    }

    public List<LockedRegion> listLockedRegions(String worldId, String dimensionIdOrNull, long nowMillis) {
        if (worldId == null || worldId.isBlank()) {
            return List.of();
        }
        List<LockedRegion> out = new ArrayList<>();
        for (SchematicMetadata meta : metadataCache.values()) {
            if (meta.state == SchematicState.REVOKED) {
                continue;
            }
            if (meta.sourceRegionLocked
                    && worldId.equals(meta.sourceWorldId)
                    && meta.sourceDimension != null
                    && (dimensionIdOrNull == null || dimensionIdOrNull.equals(meta.sourceDimension))) {
                out.add(new LockedRegion(
                        meta.id, meta.name, meta.creatorName, meta.sourceWorldId, meta.sourceDimension,
                        meta.sourceMinX, meta.sourceMinY, meta.sourceMinZ,
                        meta.sourceMaxX, meta.sourceMaxY, meta.sourceMaxZ,
                        LockedRegion.Kind.SAVED_SOURCE
                ));
            }
            if (meta.isUndoWindowOpen(nowMillis)
                    && undoPresentSet.contains(meta.id)
                    && worldId.equals(meta.lastPlacedWorldId)
                    && meta.lastPlacedDimension != null
                    && (dimensionIdOrNull == null || dimensionIdOrNull.equals(meta.lastPlacedDimension))
                    && meta.lastPlacedSizeX > 0 && meta.lastPlacedSizeY > 0 && meta.lastPlacedSizeZ > 0) {
                out.add(new LockedRegion(
                        meta.id, meta.name, meta.lastPlacedByName, meta.lastPlacedWorldId, meta.lastPlacedDimension,
                        meta.lastPlacedX, meta.lastPlacedY, meta.lastPlacedZ,
                        meta.lastPlacedX + meta.lastPlacedSizeX - 1,
                        meta.lastPlacedY + meta.lastPlacedSizeY - 1,
                        meta.lastPlacedZ + meta.lastPlacedSizeZ - 1,
                        LockedRegion.Kind.ACTIVE_UNDO
                ));
            }
        }
        return out;
    }

    public SaveResult saveNewSchematic(
            String name,
            String creatorUuid,
            String creatorName,
            SchematicData data
    ) throws IOException {
        return saveNewSchematicInRegion(
                name, creatorUuid, creatorName, data,
                null, null, 0, 0, 0, 0, 0, 0,
                false, PackOnSaveMode.NONE
        );
    }

    public SaveResult saveNewSchematicInRegion(
            String name,
            String creatorUuid,
            String creatorName,
            SchematicData data,
            String sourceWorldId,
            String sourceDimension,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            boolean enforceNoOverlap,
            PackOnSaveMode packMode
    ) throws IOException {
        long now = System.currentTimeMillis();
        PackOnSaveMode effectivePackMode = packMode == null ? PackOnSaveMode.NONE : packMode;
        boolean hasRegion = sourceWorldId != null && !sourceWorldId.isBlank()
                && sourceDimension != null && !sourceDimension.isBlank();

        String id = UUID.randomUUID().toString().replace("-", "");
        String safeCreator = sanitizeFolder(creatorUuid == null || creatorUuid.isBlank() ? "unknown" : creatorUuid);
        Path dir = schematicsDir.resolve(safeCreator).resolve(id);

        String rawToken = CredentialCrypto.generateRawToken();
        String keyHash = CredentialCrypto.sha256Hex(rawToken);
        String signature = CredentialCrypto.signToken(serverHmacKey, id, rawToken);

        SchematicMetadata meta = new SchematicMetadata();
        meta.id = id;
        meta.name = name == null || name.isBlank() ? "Building-" + id.substring(0, 6) : name.trim();
        meta.creatorUuid = creatorUuid == null ? "" : creatorUuid;
        meta.creatorName = creatorName == null ? "Unknown" : creatorName;
        meta.createdAt = now;
        meta.mcVersion = data.mcVersion();
        meta.dataVersion = data.dataVersion();
        meta.sizeX = data.sizeX();
        meta.sizeY = data.sizeY();
        meta.sizeZ = data.sizeZ();
        meta.nonAirBlockCount = data.nonAirBlockCount();
        meta.blockEntityCount = data.blockEntities().size();
        meta.entityCount = data.entities().size();
        meta.hasNonVanillaBlocks = data.hasNonVanillaBlocks();
        meta.nonVanillaBlockCount = data.nonVanillaBlockCount();
        meta.nonVanillaBlockSamples = new ArrayList<>(data.nonVanillaBlockIds());
        meta.keyHash = keyHash;
        meta.keyIssuedAt = now;
        meta.keyVersion = 1;
        meta.state = SchematicState.UNUSED;
        meta.hasActiveRevision = false;
        if (hasRegion) {
            meta.sourceWorldId = sourceWorldId;
            meta.sourceDimension = sourceDimension;
            meta.sourceMinX = Math.min(minX, maxX);
            meta.sourceMinY = Math.min(minY, maxY);
            meta.sourceMinZ = Math.min(minZ, maxZ);
            meta.sourceMaxX = Math.max(minX, maxX);
            meta.sourceMaxY = Math.max(minY, maxY);
            meta.sourceMaxZ = Math.max(minZ, maxZ);
            meta.sourceRegionLocked = true;
            meta.packModeUsed = effectivePackMode;
            meta.packedCleared = effectivePackMode != PackOnSaveMode.NONE;
        }

        byte[] encodedData = SchematicCodec.encode(data);
        synchronized (regionLock) {
            if (enforceNoOverlap && hasRegion) {
                Optional<LockedRegion> conflict = findOverlappingRegion(
                        sourceWorldId, sourceDimension,
                        meta.sourceMinX, meta.sourceMinY, meta.sourceMinZ,
                        meta.sourceMaxX, meta.sourceMaxY, meta.sourceMaxZ, now
                );
                if (conflict.isPresent()) {
                    throw new RegionOverlapException(conflict.get());
                }
            }
            Files.createDirectories(dir);
            synchronized (lockFor(id)) {
                writeBytesAtomic(dir.resolve(ORIGINAL_FILE), encodedData);
                writeMetadataAtomic(dir, meta);
                idToDirIndex.put(id, dir);
                metadataCache.put(id, meta.copy());
            }
        }

        ClientCredential cred = new ClientCredential(
                id, meta.name, meta.creatorName,
                meta.sizeX, meta.sizeY, meta.sizeZ,
                now, meta.hasNonVanillaBlocks, meta.nonVanillaBlockCount,
                rawToken, signature
        );
        String envelope = CredentialCrypto.encodeEnvelope(cred);
        appendAudit("SAVE", id, creatorName + "(" + creatorUuid + ")",
                "name=" + meta.name + " size=" + meta.sizeX + "x" + meta.sizeY + "x" + meta.sizeZ
                        + " nonVanilla=" + meta.nonVanillaBlockCount
                        + (hasRegion ? " region=" + sourceDimension + ":" + meta.sourceMinX + "," + meta.sourceMinY + "," + meta.sourceMinZ
                        + ".." + meta.sourceMaxX + "," + meta.sourceMaxY + "," + meta.sourceMaxZ + " pack=" + effectivePackMode : ""));
        return new SaveResult(meta.copy(), cred, envelope);
    }

    /**
     * Zero-disk-I/O pure key verification ("一图一证 + 纯认密钥不限账号").
     */
    public VerificationResult verifyCredential(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature
    ) {
        SchematicMetadata cached = metadataCache.get(schematicId);
        if (cached == null) {
            return new VerificationResult(false, "not_found", null, false);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null) {
                return new VerificationResult(false, "not_found", null, false);
            }
            if (meta.state == SchematicState.REVOKED) {
                return new VerificationResult(false, "revoked", meta.copy(), false);
            }
            if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                return new VerificationResult(false, "invalid_key", null, false);
            }
            if (requireServerSignature
                    && !CredentialCrypto.verifyServerSignature(serverHmacKey, schematicId, rawToken, signature)) {
                return new VerificationResult(false, "invalid_signature", null, false);
            }
            return new VerificationResult(true, "ok", meta.copy(), undoPresentSet.contains(schematicId));
        }
    }

    public SchematicData loadActiveSchematic(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null) {
                throw new IOException("Schematic metadata missing: " + schematicId);
            }
            Path activePath = dir.resolve(ACTIVE_FILE);
            Path target = (meta.hasActiveRevision && Files.exists(activePath))
                    ? activePath
                    : dir.resolve(ORIGINAL_FILE);
            return SchematicCodec.readFromFile(target);
        }
    }

    public SchematicData loadOriginalSchematic(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (lockFor(schematicId)) {
            return SchematicCodec.readFromFile(dir.resolve(ORIGINAL_FILE));
        }
    }

    public boolean beginPlacement(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return false;
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null) {
                return false;
            }
            if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                return false;
            }
            if (requireServerSignature
                    && !CredentialCrypto.verifyServerSignature(serverHmacKey, schematicId, rawToken, signature)) {
                return false;
            }
            if (meta.state != SchematicState.UNUSED) {
                return false;
            }
            meta.state = SchematicState.PLACING;
            writeMetadataAtomic(dir, meta);
            return true;
        }
    }

    public void abortPlacement(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return;
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta != null && meta.state == SchematicState.PLACING) {
                meta.state = SchematicState.UNUSED;
                writeMetadataAtomic(dir, meta);
            }
        }
    }

    public SchematicMetadata completePlacement(
            String schematicId,
            UndoSnapshotData undoSnapshot,
            String actorUuid,
            String actorName
    ) throws IOException {
        return completePlacement(schematicId, undoSnapshot, actorUuid, actorName, null);
    }

    public SchematicMetadata completePlacement(
            String schematicId,
            UndoSnapshotData undoSnapshot,
            String actorUuid,
            String actorName,
            String placedWorldId
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (regionLock) {
            synchronized (lockFor(schematicId)) {
                SchematicMetadata meta = metadataCache.get(schematicId);
                if (meta == null) {
                    throw new IOException("Schematic metadata missing: " + schematicId);
                }
                if (undoSnapshot != null && undoSnapshot.undoDeadlineMillis() > undoSnapshot.placedAtMillis()) {
                    writeBytesAtomic(undoFileFor(schematicId), UndoSnapshotCodec.encode(undoSnapshot));
                    undoPresentSet.add(schematicId);
                    meta.undoDeadline = undoSnapshot.undoDeadlineMillis();
                } else {
                    Files.deleteIfExists(undoFileFor(schematicId));
                    undoPresentSet.remove(schematicId);
                    meta.undoDeadline = 0;
                }

                meta.state = SchematicState.USED;
                meta.useCount++;
                meta.lastPlacedByUuid = actorUuid;
                meta.lastPlacedByName = actorName;
                meta.lastPlacedAt = undoSnapshot != null ? undoSnapshot.placedAtMillis() : System.currentTimeMillis();
                if (undoSnapshot != null) {
                    meta.lastPlacedWorldId = placedWorldId;
                    meta.lastPlacedDimension = undoSnapshot.dimensionId();
                    meta.lastPlacedX = undoSnapshot.originX();
                    meta.lastPlacedY = undoSnapshot.originY();
                    meta.lastPlacedZ = undoSnapshot.originZ();
                    meta.lastPlacedSizeX = undoSnapshot.sizeX();
                    meta.lastPlacedSizeY = undoSnapshot.sizeY();
                    meta.lastPlacedSizeZ = undoSnapshot.sizeZ();
                    meta.lastRotation = undoSnapshot.rotation();
                    meta.lastMirror = undoSnapshot.mirror();
                    meta.lastIgnoreAir = undoSnapshot.ignoreAir();
                }
                // Once a FULL_CLEAR schematic is placed, its source hole is already empty and can no longer be unpacked.
                // Release sourceRegionLocked automatically so the emptied plot can be reused immediately.
                if (meta.packModeUsed == PackOnSaveMode.FULL_CLEAR) {
                    meta.sourceRegionLocked = false;
                    meta.packedCleared = false;
                }
                writeMetadataAtomic(dir, meta);
                appendAudit("PLACE", schematicId, actorName + "(" + actorUuid + ")",
                        "dim=" + meta.lastPlacedDimension
                                + " origin=" + meta.lastPlacedX + "," + meta.lastPlacedY + "," + meta.lastPlacedZ
                                + " rot=" + meta.lastRotation + " mirror=" + meta.lastMirror
                                + " ignoreAir=" + meta.lastIgnoreAir
                                + " sourceUnlocked=" + (!meta.sourceRegionLocked));
                return meta.copy();
            }
        }
    }

    public Optional<UndoSnapshotData> beginUndo(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature,
            boolean adminBypass
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null || meta.state != SchematicState.USED) {
                return Optional.empty();
            }
            if (!adminBypass) {
                if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                    return Optional.empty();
                }
                if (requireServerSignature
                        && !CredentialCrypto.verifyServerSignature(serverHmacKey, schematicId, rawToken, signature)) {
                    return Optional.empty();
                }
                if (!meta.isUndoWindowOpen(System.currentTimeMillis())) {
                    return Optional.empty();
                }
            }
            Path undoFile = undoFileFor(schematicId);
            if (!Files.exists(undoFile)) {
                undoPresentSet.remove(schematicId);
                return Optional.empty();
            }
            UndoSnapshotData snapshot = UndoSnapshotCodec.readFromFile(undoFile);
            meta.state = SchematicState.UNDOING;
            writeMetadataAtomic(dir, meta);
            return Optional.of(snapshot);
        }
    }

    public void abortUndo(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return;
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta != null && meta.state == SchematicState.UNDOING) {
                meta.state = SchematicState.USED;
                writeMetadataAtomic(dir, meta);
            }
        }
    }

    public SchematicMetadata completeUndo(
            String schematicId,
            SchematicData recapturedCurrentState,
            String actorName
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null) {
                throw new IOException("Schematic metadata missing: " + schematicId);
            }
            writeBytesAtomic(dir.resolve(ACTIVE_FILE), SchematicCodec.encode(recapturedCurrentState));
            Files.deleteIfExists(undoFileFor(schematicId));
            undoPresentSet.remove(schematicId);

            meta.hasActiveRevision = true;
            meta.state = SchematicState.UNUSED;
            meta.undoCount++;
            meta.undoDeadline = 0;
            meta.sizeX = recapturedCurrentState.sizeX();
            meta.sizeY = recapturedCurrentState.sizeY();
            meta.sizeZ = recapturedCurrentState.sizeZ();
            meta.nonAirBlockCount = recapturedCurrentState.nonAirBlockCount();
            meta.blockEntityCount = recapturedCurrentState.blockEntities().size();
            meta.entityCount = recapturedCurrentState.entities().size();
            meta.hasNonVanillaBlocks = recapturedCurrentState.hasNonVanillaBlocks();
            meta.nonVanillaBlockCount = recapturedCurrentState.nonVanillaBlockCount();
            meta.nonVanillaBlockSamples = new ArrayList<>(recapturedCurrentState.nonVanillaBlockIds());
            meta.mcVersion = recapturedCurrentState.mcVersion();
            meta.dataVersion = recapturedCurrentState.dataVersion();

            writeMetadataAtomic(dir, meta);
            appendAudit("UNDO_RECAPTURE", schematicId, actorName,
                    "newSize=" + meta.sizeX + "x" + meta.sizeY + "x" + meta.sizeZ
                            + " nonAir=" + meta.nonAirBlockCount
                            + " be=" + meta.blockEntityCount
                            + " ent=" + meta.entityCount);
            return meta.copy();
        }
    }

    public Optional<SchematicMetadata> beginRevoke(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature,
            boolean adminBypass
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null || meta.state != SchematicState.UNUSED) {
                return Optional.empty();
            }
            if (!adminBypass) {
                if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                    return Optional.empty();
                }
                if (requireServerSignature
                        && !CredentialCrypto.verifyServerSignature(serverHmacKey, schematicId, rawToken, signature)) {
                    return Optional.empty();
                }
            }
            meta.state = SchematicState.REVOKING;
            writeMetadataAtomic(dir, meta);
            return Optional.of(meta.copy());
        }
    }

    public void abortRevoke(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return;
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta != null && meta.state == SchematicState.REVOKING) {
                meta.state = SchematicState.UNUSED;
                writeMetadataAtomic(dir, meta);
            }
        }
    }

    public SchematicMetadata completeRevoke(
            String schematicId,
            String actorName,
            boolean unpackedToSource
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (regionLock) {
            synchronized (lockFor(schematicId)) {
                SchematicMetadata meta = metadataCache.get(schematicId);
                if (meta == null) {
                    throw new IOException("Schematic metadata missing: " + schematicId);
                }
                meta.state = SchematicState.REVOKED;
                meta.sourceRegionLocked = false;
                meta.packedCleared = false;
                meta.keyHash = "";
                meta.revokedAt = System.currentTimeMillis();
                meta.revokedByName = actorName;
                writeMetadataAtomic(dir, meta);
                appendAudit("REVOKE", schematicId, actorName, "unpackedToSource=" + unpackedToSource);
                return meta.copy();
            }
        }
    }

    public Optional<SchematicMetadata> finalizePlacement(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature,
            boolean adminBypass,
            String actorName
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (regionLock) {
            synchronized (lockFor(schematicId)) {
                SchematicMetadata meta = metadataCache.get(schematicId);
                if (meta == null || meta.state != SchematicState.USED) {
                    return Optional.empty();
                }
                if (!adminBypass) {
                    if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                        return Optional.empty();
                    }
                    if (requireServerSignature
                            && !CredentialCrypto.verifyServerSignature(serverHmacKey, schematicId, rawToken, signature)) {
                        return Optional.empty();
                    }
                }
                if (!undoPresentSet.contains(schematicId) && meta.undoDeadline <= 0L) {
                    return Optional.empty();
                }
                Files.deleteIfExists(undoFileFor(schematicId));
                undoPresentSet.remove(schematicId);
                meta.undoDeadline = 0L;
                writeMetadataAtomic(dir, meta);
                appendAudit("FINALIZE", schematicId, actorName, "undoClosed=true");
                return Optional.of(meta.copy());
            }
        }
    }

    public Optional<SchematicMetadata> adminUnlockRegion(String schematicId, String adminName) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (regionLock) {
            synchronized (lockFor(schematicId)) {
                SchematicMetadata meta = metadataCache.get(schematicId);
                if (meta == null) {
                    return Optional.empty();
                }
                boolean sourceUnlocked = meta.sourceRegionLocked;
                boolean undoClosed = undoPresentSet.contains(schematicId) || meta.undoDeadline > 0L;
                meta.sourceRegionLocked = false;
                if (sourceUnlocked) {
                    meta.packedCleared = false;
                }
                if (undoClosed) {
                    Files.deleteIfExists(undoFileFor(schematicId));
                    undoPresentSet.remove(schematicId);
                    meta.undoDeadline = 0L;
                }
                writeMetadataAtomic(dir, meta);
                appendAudit("ADMIN_UNLOCK_REGION", schematicId, adminName,
                        "sourceUnlocked=" + sourceUnlocked + " undoClosed=" + undoClosed);
                return Optional.of(meta.copy());
            }
        }
    }

    public Optional<SchematicMetadata> adminReset(String schematicId, boolean revertToOriginal, String adminName) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (regionLock) {
            synchronized (lockFor(schematicId)) {
                SchematicMetadata meta = metadataCache.get(schematicId);
                if (meta == null) {
                    return Optional.empty();
                }
                meta.state = SchematicState.UNUSED;
                meta.undoDeadline = 0;
                Files.deleteIfExists(undoFileFor(schematicId));
                undoPresentSet.remove(schematicId);

                if (revertToOriginal) {
                    meta.hasActiveRevision = false;
                    SchematicData orig = SchematicCodec.readFromFile(dir.resolve(ORIGINAL_FILE));
                    meta.sizeX = orig.sizeX();
                    meta.sizeY = orig.sizeY();
                    meta.sizeZ = orig.sizeZ();
                    meta.nonAirBlockCount = orig.nonAirBlockCount();
                    meta.blockEntityCount = orig.blockEntities().size();
                    meta.entityCount = orig.entities().size();
                    meta.hasNonVanillaBlocks = orig.hasNonVanillaBlocks();
                    meta.nonVanillaBlockCount = orig.nonVanillaBlockCount();
                    meta.nonVanillaBlockSamples = new ArrayList<>(orig.nonVanillaBlockIds());
                    meta.mcVersion = orig.mcVersion();
                    meta.dataVersion = orig.dataVersion();
                }
                writeMetadataAtomic(dir, meta);
                appendAudit("ADMIN_RESET", schematicId, adminName, "revertToOriginal=" + revertToOriginal);
                return Optional.of(meta.copy());
            }
        }
    }

    public Optional<SaveResult> adminReissueCredential(String schematicId, String adminName) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = metadataCache.get(schematicId);
            if (meta == null) {
                return Optional.empty();
            }
            String rawToken = CredentialCrypto.generateRawToken();
            String keyHash = CredentialCrypto.sha256Hex(rawToken);
            String signature = CredentialCrypto.signToken(serverHmacKey, schematicId, rawToken);

            meta.keyHash = keyHash;
            meta.keyIssuedAt = System.currentTimeMillis();
            meta.keyVersion++;
            writeMetadataAtomic(dir, meta);

            ClientCredential cred = new ClientCredential(
                    meta.id, meta.name, meta.creatorName,
                    meta.sizeX, meta.sizeY, meta.sizeZ,
                    meta.createdAt, meta.hasNonVanillaBlocks, meta.nonVanillaBlockCount,
                    rawToken, signature
            );
            String envelope = CredentialCrypto.encodeEnvelope(cred);
            appendAudit("ADMIN_REISSUE", schematicId, adminName, "keyVersion=" + meta.keyVersion);
            return Optional.of(new SaveResult(meta.copy(), cred, envelope));
        }
    }

    public Optional<String> resolvePrefixId(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return Optional.empty();
        }
        if (idToDirIndex.containsKey(prefix)) {
            return Optional.of(prefix);
        }
        List<String> matches = idToDirIndex.keySet().stream()
                .filter(id -> id.startsWith(prefix))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    public boolean hasUndoSnapshot(String schematicId) {
        return undoPresentSet.contains(schematicId);
    }

    private Path undoFileFor(String schematicId) {
        return undoDir.resolve(schematicId + ".kybundo");
    }

    private static SchematicMetadata readMetadataFile(Path file) throws IOException {
        if (!Files.exists(file)) {
            return null;
        }
        return GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), SchematicMetadata.class);
    }

    private static void writeMetadataAtomic(Path dir, SchematicMetadata meta) throws IOException {
        writeBytesAtomic(dir.resolve(META_FILE), GSON.toJson(meta).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesAtomic(Path target, byte[] data) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private synchronized void appendAudit(String action, String schematicId, String actor, String details) {
        try {
            String line = Instant.now() + " [" + action + "] id=" + schematicId
                    + " actor=" + actor + " " + details + System.lineSeparator();
            Files.writeString(auditLogFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeFolder(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
