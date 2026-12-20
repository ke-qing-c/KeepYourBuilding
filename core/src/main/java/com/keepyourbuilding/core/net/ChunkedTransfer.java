package com.keepyourbuilding.core.net;

import com.keepyourbuilding.core.KybConstants;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class ChunkedTransfer {
    private ChunkedTransfer() {
    }

    public record Chunk(int transferId, int chunkIndex, int totalChunks, byte[] data) {
        public Chunk {
            data = Arrays.copyOf(data, data.length);
        }

        @Override
        public byte[] data() {
            return Arrays.copyOf(data, data.length);
        }
    }

    public static List<Chunk> split(int transferId, byte[] payload) {
        int chunkSize = KybConstants.PREVIEW_CHUNK_SIZE;
        int totalChunks = Math.max(1, (payload.length + chunkSize - 1) / chunkSize);
        List<Chunk> chunks = new ArrayList<>(totalChunks);
        for (int i = 0; i < totalChunks; i++) {
            int start = i * chunkSize;
            int end = Math.min(payload.length, start + chunkSize);
            chunks.add(new Chunk(transferId, i, totalChunks, Arrays.copyOfRange(payload, start, end)));
        }
        return chunks;
    }

    public static final class Assembler {
        private static final long STALE_TIMEOUT_MS = 60_000L;

        private static final class Pending {
            final int totalChunks;
            final byte[][] parts;
            int receivedCount;
            int totalBytes;
            long lastTouchMillis;

            Pending(int totalChunks) {
                this.totalChunks = totalChunks;
                this.parts = new byte[totalChunks][];
                this.lastTouchMillis = System.currentTimeMillis();
            }
        }

        private final Map<Integer, Pending> pendingMap = new ConcurrentHashMap<>();

        public synchronized Optional<byte[]> accept(Chunk chunk) {
            long now = System.currentTimeMillis();
            pendingMap.entrySet().removeIf(e -> now - e.getValue().lastTouchMillis > STALE_TIMEOUT_MS);

            if (chunk.totalChunks() <= 0 || chunk.totalChunks() > 2048
                    || chunk.chunkIndex() < 0 || chunk.chunkIndex() >= chunk.totalChunks()) {
                return Optional.empty();
            }

            Pending pending = pendingMap.computeIfAbsent(chunk.transferId(), id -> new Pending(chunk.totalChunks()));
            if (pending.totalChunks != chunk.totalChunks()) {
                pendingMap.remove(chunk.transferId());
                return Optional.empty();
            }
            pending.lastTouchMillis = now;

            if (pending.parts[chunk.chunkIndex()] == null) {
                byte[] bytes = chunk.data();
                if (pending.totalBytes + bytes.length > KybConstants.MAX_PREVIEW_BYTES) {
                    pendingMap.remove(chunk.transferId());
                    return Optional.empty();
                }
                pending.parts[chunk.chunkIndex()] = bytes;
                pending.totalBytes += bytes.length;
                pending.receivedCount++;
            }

            if (pending.receivedCount == pending.totalChunks) {
                pendingMap.remove(chunk.transferId());
                ByteArrayOutputStream baos = new ByteArrayOutputStream(pending.totalBytes);
                for (byte[] part : pending.parts) {
                    baos.writeBytes(part);
                }
                return Optional.of(baos.toByteArray());
            }
            return Optional.empty();
        }

        public synchronized void clear() {
            pendingMap.clear();
        }
    }
}
