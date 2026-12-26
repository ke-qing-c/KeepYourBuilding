package com.keepyourbuilding.core.crypto;

import com.keepyourbuilding.core.KybConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Persists encrypted {@code .kybkey} credential files on the client under
 * {@code <configDir>/keepyourbuilding/credentials/}.
 */
public final class ClientCredentialStore {
    private final Path credentialsDir;
    private final Map<String, StoredCredential> cache = new LinkedHashMap<>();

    public record StoredCredential(ClientCredential credential, String envelope, Path filePath) {
    }

    public ClientCredentialStore(Path credentialsDir) {
        this.credentialsDir = credentialsDir;
    }

    public Path credentialsDir() {
        return credentialsDir;
    }

    public synchronized void reload() throws IOException {
        cache.clear();
        Files.createDirectories(credentialsDir);
        try (Stream<Path> files = Files.list(credentialsDir)) {
            List<Path> keyFiles = files
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(KybConstants.CREDENTIAL_EXTENSION))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : keyFiles) {
                try {
                    String envelope = Files.readString(file, StandardCharsets.UTF_8).trim();
                    ClientCredential cred = CredentialCrypto.decodeEnvelope(envelope);
                    cache.put(cred.schematicId, new StoredCredential(cred, envelope, file));
                } catch (IOException ignored) {
                    // Skip unreadable/corrupt file rather than breaking all credentials
                }
            }
        }
    }

    public synchronized StoredCredential saveEnvelope(String envelope) throws IOException {
        ClientCredential cred = CredentialCrypto.decodeEnvelope(envelope);
        Files.createDirectories(credentialsDir);

        // Remove any previous file belonging to the same schematicId (e.g. after OP reissue)
        StoredCredential existing = cache.get(cred.schematicId);
        if (existing != null && Files.exists(existing.filePath())) {
            Files.deleteIfExists(existing.filePath());
        }

        String safeName = sanitizeFilename(cred.name == null ? "building" : cred.name);
        String shortId = cred.schematicId.length() > 8 ? cred.schematicId.substring(0, 8) : cred.schematicId;
        Path target = credentialsDir.resolve(safeName + "_" + shortId + KybConstants.CREDENTIAL_EXTENSION);
        Path tmp = credentialsDir.resolve(safeName + "_" + shortId + ".tmp");
        Files.writeString(tmp, envelope.trim(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }

        StoredCredential stored = new StoredCredential(cred, envelope.trim(), target);
        cache.put(cred.schematicId, stored);
        return stored;
    }

    public synchronized StoredCredential importFromFile(Path externalFile) throws IOException {
        String content = Files.readString(externalFile, StandardCharsets.UTF_8);
        return saveEnvelope(content);
    }

    public synchronized boolean deleteLocal(String schematicId) throws IOException {
        StoredCredential existing = cache.remove(schematicId);
        if (existing != null) {
            return Files.deleteIfExists(existing.filePath());
        }
        return false;
    }

    public synchronized List<StoredCredential> listAll() {
        List<StoredCredential> list = new ArrayList<>(cache.values());
        list.sort(Comparator.comparingLong((StoredCredential s) -> s.credential().createdAt).reversed());
        return list;
    }

    public synchronized Optional<StoredCredential> findBySchematicId(String schematicId) {
        return Optional.ofNullable(cache.get(schematicId));
    }

    private static String sanitizeFilename(String name) {
        String cleaned = name.replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_");
        if (cleaned.isBlank()) {
            return "building";
        }
        return cleaned.length() > 32 ? cleaned.substring(0, 32) : cleaned;
    }
}
