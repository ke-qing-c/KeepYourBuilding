package com.keepyourbuilding.core.crypto;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.keepyourbuilding.core.KybConstants;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Cryptographic utilities for issuing, encrypting, exporting, importing, and verifying credentials.
 * Caches derived keys and ThreadLocal SHA-256 / HMAC-SHA256 primitives for low-overhead verification.
 */
public final class CredentialCrypto {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final byte[] ENVELOPE_KEY_MATERIAL =
            "KeepYourBuilding::CredentialEnvelope::AES256GCM::v1".getBytes(StandardCharsets.UTF_8);

    private static final SecretKeySpec CACHED_ENVELOPE_KEY = createEnvelopeKey();

    private static final ThreadLocal<MessageDigest> SHA256_TL = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    });

    private static final ThreadLocal<Mac> HMAC_SHA256_TL = ThreadLocal.withInitial(() -> {
        try {
            return Mac.getInstance("HmacSHA256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    });

    private CredentialCrypto() {
    }

    public static byte[] loadOrCreateServerSecret(Path secretFile) throws IOException {
        if (Files.exists(secretFile)) {
            String raw = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
            byte[] decoded = Base64.getUrlDecoder().decode(raw);
            if (decoded.length == 32) {
                return decoded;
            }
        }
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        Files.createDirectories(secretFile.getParent());
        Files.writeString(secretFile, Base64.getUrlEncoder().withoutPadding().encodeToString(secret), StandardCharsets.UTF_8);
        return secret;
    }

    public static SecretKeySpec createServerHmacKey(byte[] serverSecret) {
        return new SecretKeySpec(serverSecret, "HmacSHA256");
    }

    public static String generateRawToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String sha256Hex(String input) {
        MessageDigest md = SHA256_TL.get();
        md.reset();
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    public static String signToken(byte[] serverSecret, String schematicId, String rawToken) {
        return signToken(createServerHmacKey(serverSecret), schematicId, rawToken);
    }

    public static String signToken(SecretKeySpec hmacKey, String schematicId, String rawToken) {
        try {
            Mac mac = HMAC_SHA256_TL.get();
            mac.init(hmacKey);
            byte[] data = (schematicId + ":" + rawToken).getBytes(StandardCharsets.UTF_8);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 init failed", e);
        }
    }

    public static boolean verifyTokenHash(String rawToken, String expectedHashHex) {
        if (rawToken == null || expectedHashHex == null || rawToken.isBlank() || expectedHashHex.isBlank()) {
            return false;
        }
        String computed = sha256Hex(rawToken);
        return MessageDigest.isEqual(
                computed.getBytes(StandardCharsets.UTF_8),
                expectedHashHex.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static boolean verifyServerSignature(byte[] serverSecret, String schematicId, String rawToken, String signature) {
        if (serverSecret == null) return false;
        return verifyServerSignature(createServerHmacKey(serverSecret), schematicId, rawToken, signature);
    }

    public static boolean verifyServerSignature(SecretKeySpec hmacKey, String schematicId, String rawToken, String signature) {
        if (hmacKey == null || schematicId == null || rawToken == null || signature == null) {
            return false;
        }
        String expected = signToken(hmacKey, schematicId, rawToken);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String encodeEnvelope(ClientCredential credential) {
        try {
            byte[] plaintext = GSON.toJson(credential).getBytes(StandardCharsets.UTF_8);
            byte[] iv = new byte[GCM_IV_LEN];
            RANDOM.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, CACHED_ENVELOPE_KEY, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext);

            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);

            return KybConstants.CREDENTIAL_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt credential envelope", e);
        }
    }

    public static ClientCredential decodeEnvelope(String rawText) throws IOException {
        if (rawText == null) {
            throw new IOException("Empty credential");
        }
        String trimmed = rawText.trim().replaceAll("\\s+", "");
        if (!trimmed.startsWith(KybConstants.CREDENTIAL_PREFIX)) {
            throw new IOException("Credential must start with " + KybConstants.CREDENTIAL_PREFIX);
        }
        String encoded = trimmed.substring(KybConstants.CREDENTIAL_PREFIX.length());
        byte[] combined;
        try {
            combined = Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid Base64 credential payload", e);
        }
        if (combined.length <= GCM_IV_LEN + 16) {
            throw new IOException("Truncated credential payload");
        }
        byte[] iv = new byte[GCM_IV_LEN];
        byte[] ciphertext = new byte[combined.length - GCM_IV_LEN];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_LEN);
        System.arraycopy(combined, GCM_IV_LEN, ciphertext, 0, ciphertext.length);

        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, CACHED_ENVELOPE_KEY, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            ClientCredential cred = GSON.fromJson(new String(plaintext, StandardCharsets.UTF_8), ClientCredential.class);
            if (cred == null || !cred.isValidStructure()) {
                throw new IOException("Decoded credential is missing required fields");
            }
            return cred;
        } catch (GeneralSecurityException e) {
            throw new IOException("Corrupted or tampered credential", e);
        }
    }

    private static SecretKeySpec createEnvelopeKey() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = md.digest(ENVELOPE_KEY_MATERIAL);
            return new SecretKeySpec(keyBytes, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
