package com.keepyourbuilding.core.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.CredentialCrypto;
import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.io.UndoSnapshotCodec;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.UndoSnapshotData;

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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Thread-safe, atomic server-side schematic archive repository.
 *
 * Directory layout (independent of Minecraft world/ folder):
 * <pre>
 * &lt;storageRoot&gt;/
 * ├── server_secret.key
 * ├── audit.log
 * ├── schematics/
 * │   └── &lt;creatorUuid&gt;/
 * │       └── &lt;schematicId&gt;/
 * │           ├── meta.json
 * │           ├── original.kyb   (permanent read-only archive, NEVER deleted or overwritten)
 * │           └── active.kyb     (latest recaptured building state after Undo)
 * └── undo/
 *     └── &lt;schematicId&gt;.kybundo  (persisted 7-real-day terrain snapshot)
 * </pre>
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
    private final byte[] serverSecret;

    private final Map<String, Path> idToDirIndex = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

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
        this.serverSecret = CredentialCrypto.loadOrCreateServerSecret(this.storageRoot.resolve("server_secret.key"));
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

                    // Recover cleanly from server crashes mid-operation
                    if (meta.state == SchematicState.PLACING) {
                        meta.state = Files.exists(undoFileFor(meta.id)) ? SchematicState.USED : SchematicState.UNUSED;
                        writeMetadataAtomic(dir, meta);
                    } else if (meta.state == SchematicState.UNDOING) {
                        meta.state = Files.exists(undoFileFor(meta.id)) ? SchematicState.USED : SchematicState.UNUSED;
                        writeMetadataAtomic(dir, meta);
                    }
                } catch (IOException ignored) {
                    // Ignore malformed folder
                }
            }
        }
    }

    public int countByCreator(String creatorUuid) throws IOException {
        int count = 0;
        for (SchematicMetadata meta : listAllMetadata()) {
            if (creatorUuid.equals(meta.creatorUuid)) {
                count++;
            }
        }
        return count;
    }

    public List<SchematicMetadata> listAllMetadata() throws IOException {
        List<SchematicMetadata> result = new ArrayList<>();
        for (Map.Entry<String, Path> entry : idToDirIndex.entrySet()) {
            Path metaPath = entry.getValue().resolve(META_FILE);
            if (Files.exists(metaPath)) {
                try {
                    SchematicMetadata meta = readMetadataFile(metaPath);
                    if (meta != null) {
                        result.add(meta);
                    }
                } catch (IOException ignored) {
                }
            }
        }
        result.sort(Comparator.comparingLong((SchematicMetadata m) -> m.createdAt).reversed());
        return result;
    }

    public Optional<SchematicMetadata> getMetadata(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            Path metaPath = dir.resolve(META_FILE);
            if (!Files.exists(metaPath)) {
                return Optional.empty();
            }
            return Optional.ofNullable(readMetadataFile(metaPath));
        }
    }

    public SaveResult saveNewSchematic(
            String name,
            String creatorUuid,
            String creatorName,
            SchematicData data
    ) throws IOException {
        String id = UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        String safeCreator = sanitizeFolder(creatorUuid == null || creatorUuid.isBlank() ? "unknown" : creatorUuid);
        Path dir = schematicsDir.resolve(safeCreator).resolve(id);
        Files.createDirectories(dir);

        String rawToken = CredentialCrypto.generateRawToken();
        String keyHash = CredentialCrypto.sha256Hex(rawToken);
        String signature = CredentialCrypto.signToken(serverSecret, id, rawToken);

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

        synchronized (lockFor(id)) {
            writeBytesAtomic(dir.resolve(ORIGINAL_FILE), SchematicCodec.encode(data));
            writeMetadataAtomic(dir, meta);
            idToDirIndex.put(id, dir);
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
                        + " nonVanilla=" + meta.nonVanillaBlockCount);
        return new SaveResult(meta.copy(), cred, envelope);
    }

    /**
     * Pure key verification ("一图一证 + 纯认密钥不限账号").
     */
    public VerificationResult verifyCredential(
            String schematicId,
            String rawToken,
            String signature,
            boolean requireServerSignature
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return new VerificationResult(false, "not_found", null, false);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                return new VerificationResult(false, "not_found", null, false);
            }
            if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                return new VerificationResult(false, "invalid_key", null, false);
            }
            if (requireServerSignature
                    && !CredentialCrypto.verifyServerSignature(serverSecret, schematicId, rawToken, signature)) {
                return new VerificationResult(false, "invalid_signature", null, false);
            }
            boolean hasUndo = Files.exists(undoFileFor(schematicId));
            return new VerificationResult(true, "ok", meta.copy(), hasUndo);
        }
    }

    public SchematicData loadActiveSchematic(String schematicId) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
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

    /**
     * Atomically reserves a schematic for placement so duplicate concurrent requests cannot place it twice.
     */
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
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                return false;
            }
            if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                return false;
            }
            if (requireServerSignature
                    && !CredentialCrypto.verifyServerSignature(serverSecret, schematicId, rawToken, signature)) {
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
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta != null && meta.state == SchematicState.PLACING) {
                meta.state = SchematicState.UNUSED;
                writeMetadataAtomic(dir, meta);
            }
        }
    }

    /**
     * Marks the schematic USED (never deleting original.kyb) and persists the 7-day Undo terrain snapshot.
     */
    public SchematicMetadata completePlacement(
            String schematicId,
            UndoSnapshotData undoSnapshot,
            String actorUuid,
            String actorName
    ) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            throw new IOException("Schematic not found: " + schematicId);
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                throw new IOException("Schematic metadata missing: " + schematicId);
            }
            if (undoSnapshot != null && undoSnapshot.undoDeadlineMillis() > undoSnapshot.placedAtMillis()) {
                writeBytesAtomic(undoFileFor(schematicId), UndoSnapshotCodec.encode(undoSnapshot));
                meta.undoDeadline = undoSnapshot.undoDeadlineMillis();
            } else {
                Files.deleteIfExists(undoFileFor(schematicId));
                meta.undoDeadline = 0;
            }

            meta.state = SchematicState.USED;
            meta.useCount++;
            meta.lastPlacedByUuid = actorUuid;
            meta.lastPlacedByName = actorName;
            meta.lastPlacedAt = undoSnapshot != null ? undoSnapshot.placedAtMillis() : System.currentTimeMillis();
            if (undoSnapshot != null) {
                meta.lastPlacedDimension = undoSnapshot.dimensionId();
                meta.lastPlacedX = undoSnapshot.originX();
                meta.lastPlacedY = undoSnapshot.originY();
                meta.lastPlacedZ = undoSnapshot.originZ();
                meta.lastRotation = undoSnapshot.rotation();
                meta.lastMirror = undoSnapshot.mirror();
                meta.lastIgnoreAir = undoSnapshot.ignoreAir();
            }
            writeMetadataAtomic(dir, meta);
            appendAudit("PLACE", schematicId, actorName + "(" + actorUuid + ")",
                    "dim=" + meta.lastPlacedDimension
                            + " origin=" + meta.lastPlacedX + "," + meta.lastPlacedY + "," + meta.lastPlacedZ
                            + " rot=" + meta.lastRotation + " mirror=" + meta.lastMirror
                            + " ignoreAir=" + meta.lastIgnoreAir);
            return meta.copy();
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
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null || meta.state != SchematicState.USED) {
                return Optional.empty();
            }
            if (!adminBypass) {
                if (!CredentialCrypto.verifyTokenHash(rawToken, meta.keyHash)) {
                    return Optional.empty();
                }
                if (requireServerSignature
                        && !CredentialCrypto.verifyServerSignature(serverSecret, schematicId, rawToken, signature)) {
                    return Optional.empty();
                }
                if (!meta.isUndoWindowOpen(System.currentTimeMillis())) {
                    return Optional.empty();
                }
            }
            Path undoFile = undoFileFor(schematicId);
            if (!Files.exists(undoFile)) {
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
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta != null && meta.state == SchematicState.UNDOING) {
                meta.state = SchematicState.USED;
                writeMetadataAtomic(dir, meta);
            }
        }
    }

    /**
     * Completes an Undo:
     * 1. Keeps {@code original.kyb} completely intact as a permanent read-only archive.
     * 2. Writes the recaptured live building state to {@code active.kyb} (anti-dupe!).
     * 3. Removes the consumed undo snapshot and restores {@code UNUSED} eligibility.
     */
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
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                throw new IOException("Schematic metadata missing: " + schematicId);
            }
            writeBytesAtomic(dir.resolve(ACTIVE_FILE), SchematicCodec.encode(recapturedCurrentState));
            Files.deleteIfExists(undoFileFor(schematicId));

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

    public Optional<SchematicMetadata> adminReset(String schematicId, boolean revertToOriginal, String adminName) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                return Optional.empty();
            }
            meta.state = SchematicState.UNUSED;
            meta.undoDeadline = 0;
            Files.deleteIfExists(undoFileFor(schematicId));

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

    public Optional<SaveResult> adminReissueCredential(String schematicId, String adminName) throws IOException {
        Path dir = idToDirIndex.get(schematicId);
        if (dir == null) {
            return Optional.empty();
        }
        synchronized (lockFor(schematicId)) {
            SchematicMetadata meta = readMetadataFile(dir.resolve(META_FILE));
            if (meta == null) {
                return Optional.empty();
            }
            String rawToken = CredentialCrypto.generateRawToken();
            String keyHash = CredentialCrypto.sha256Hex(rawToken);
            String signature = CredentialCrypto.signToken(serverSecret, schematicId, rawToken);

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
        return Files.exists(undoFileFor(schematicId));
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
