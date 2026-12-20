package com.keepyourbuilding.core.io;

import com.keepyourbuilding.core.KybConstants;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.SchematicData;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * High-throughput, 100% format-v1 compatible GZIP binary codec for {@link SchematicData}.
 * Uses 64 KB GZIP buffers, tuned compression levels, and bulk single-byte-fast-path VarInt loops
 * to eliminate per-voxel virtual I/O and synchronization overhead.
 */
public final class SchematicCodec {
    private static final int MAX_PALETTE_SIZE = 1_000_000;
    private static final int MAX_VOLUME = 32_000_000;
    static final int IO_BUFFER_SIZE = 65536;
    private static final int ARCHIVE_COMPRESSION_LEVEL = 3;
    private static final int PREVIEW_COMPRESSION_LEVEL = Deflater.BEST_SPEED;

    private SchematicCodec() {
    }

    public static byte[] encode(SchematicData data) throws IOException {
        return encodeInternal(data, true, ARCHIVE_COMPRESSION_LEVEL);
    }

    /**
     * Strips BlockEntity NBT and Entities and uses BEST_SPEED GZIP for fast real-time preview streaming.
     */
    public static byte[] encodePreviewOnly(SchematicData data) throws IOException {
        return encodeInternal(data, false, PREVIEW_COMPRESSION_LEVEL);
    }

    public static void writeToFile(Path path, SchematicData data) throws IOException {
        byte[] bytes = encode(data);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
    }

    public static SchematicData readFromFile(Path path) throws IOException {
        return decode(Files.readAllBytes(path));
    }

    private static byte[] encodeInternal(SchematicData data, boolean includeNbtAndEntities, int compressionLevel) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
        try (GZIPOutputStream gzip = new LeveledGzipOutputStream(baos, IO_BUFFER_SIZE, compressionLevel);
             BufferedOutputStream bos = new BufferedOutputStream(gzip, IO_BUFFER_SIZE);
             DataOutputStream out = new DataOutputStream(bos)) {
            out.writeInt(KybConstants.ARCHIVE_MAGIC);
            out.writeInt(KybConstants.ARCHIVE_FORMAT_VERSION);
            out.writeInt(data.dataVersion());
            out.writeUTF(data.mcVersion());
            out.writeInt(data.sizeX());
            out.writeInt(data.sizeY());
            out.writeInt(data.sizeZ());

            writePalette(out, data.palette());

            int[] indices = data.blockIndices();
            writeVarInt(out, indices.length);
            out.flush();
            writeVarIntArrayBulk(bos, indices);

            if (includeNbtAndEntities) {
                List<BlockEntityRecord> blockEntities = data.blockEntities();
                out.writeInt(blockEntities.size());
                for (BlockEntityRecord be : blockEntities) {
                    out.writeInt(be.x());
                    out.writeInt(be.y());
                    out.writeInt(be.z());
                    out.writeUTF(be.blockEntityId());
                    be.writeNbtTo(out);
                }

                List<EntityRecord> entities = data.entities();
                out.writeInt(entities.size());
                for (EntityRecord ent : entities) {
                    out.writeDouble(ent.x());
                    out.writeDouble(ent.y());
                    out.writeDouble(ent.z());
                    out.writeUTF(ent.entityId());
                    ent.writeNbtTo(out);
                }
            } else {
                out.writeInt(0);
                out.writeInt(0);
            }
            out.flush();
        }
        return baos.toByteArray();
    }

    public static SchematicData decode(byte[] bytes) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes), IO_BUFFER_SIZE);
             FastBufferedInputStream fbis = new FastBufferedInputStream(gzip, IO_BUFFER_SIZE);
             DataInputStream in = new DataInputStream(fbis)) {
            int magic = in.readInt();
            if (magic != KybConstants.ARCHIVE_MAGIC) {
                throw new IOException("Invalid KYB schematic magic: 0x" + Integer.toHexString(magic));
            }
            int formatVersion = in.readInt();
            if (formatVersion != KybConstants.ARCHIVE_FORMAT_VERSION) {
                throw new IOException("Unsupported KYB archive format version: " + formatVersion);
            }
            int dataVersion = in.readInt();
            String mcVersion = in.readUTF();
            int sizeX = in.readInt();
            int sizeY = in.readInt();
            int sizeZ = in.readInt();
            long volume = (long) sizeX * sizeY * sizeZ;
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || volume > MAX_VOLUME) {
                throw new IOException("Invalid schematic dimensions: " + sizeX + "x" + sizeY + "x" + sizeZ);
            }

            List<BlockStateEntry> palette = readPalette(in);

            int len = readVarInt(in);
            if (len != volume) {
                throw new IOException("Block array length mismatch: " + len + " vs " + volume);
            }
            int[] indices = new int[len];
            fbis.readVarIntArrayBulk(indices, palette.size());

            int beCount = in.readInt();
            if (beCount < 0 || beCount > MAX_VOLUME) {
                throw new IOException("Invalid block entity count: " + beCount);
            }
            List<BlockEntityRecord> blockEntities = new ArrayList<>(beCount);
            for (int i = 0; i < beCount; i++) {
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                String id = in.readUTF();
                int nbtLen = in.readInt();
                if (nbtLen < 0 || nbtLen > 16 * 1024 * 1024) {
                    throw new IOException("Invalid block entity NBT length: " + nbtLen);
                }
                byte[] nbt = in.readNBytes(nbtLen);
                if (nbt.length != nbtLen) {
                    throw new IOException("Unexpected EOF reading block entity NBT");
                }
                blockEntities.add(new BlockEntityRecord(x, y, z, id, nbt));
            }

            int entityCount = in.readInt();
            if (entityCount < 0 || entityCount > 500_000) {
                throw new IOException("Invalid entity count: " + entityCount);
            }
            List<EntityRecord> entities = new ArrayList<>(entityCount);
            for (int i = 0; i < entityCount; i++) {
                double x = in.readDouble();
                double y = in.readDouble();
                double z = in.readDouble();
                String id = in.readUTF();
                int nbtLen = in.readInt();
                if (nbtLen < 0 || nbtLen > 16 * 1024 * 1024) {
                    throw new IOException("Invalid entity NBT length: " + nbtLen);
                }
                byte[] nbt = in.readNBytes(nbtLen);
                if (nbt.length != nbtLen) {
                    throw new IOException("Unexpected EOF reading entity NBT");
                }
                entities.add(new EntityRecord(x, y, z, id, nbt));
            }

            return new SchematicData(
                    dataVersion, mcVersion, sizeX, sizeY, sizeZ,
                    palette, indices, blockEntities, entities
            );
        }
    }

    static void writePalette(DataOutputStream out, List<BlockStateEntry> palette) throws IOException {
        writeVarInt(out, palette.size());
        for (BlockStateEntry entry : palette) {
            out.writeUTF(entry.blockId());
            Map<String, String> props = entry.properties();
            writeVarInt(out, props.size());
            for (Map.Entry<String, String> prop : props.entrySet()) {
                out.writeUTF(prop.getKey());
                out.writeUTF(prop.getValue());
            }
        }
    }

    static List<BlockStateEntry> readPalette(DataInputStream in) throws IOException {
        int paletteSize = readVarInt(in);
        if (paletteSize <= 0 || paletteSize > MAX_PALETTE_SIZE) {
            throw new IOException("Invalid palette size: " + paletteSize);
        }
        List<BlockStateEntry> palette = new ArrayList<>(paletteSize);
        for (int i = 0; i < paletteSize; i++) {
            String blockId = in.readUTF();
            int propCount = readVarInt(in);
            if (propCount < 0 || propCount > 128) {
                throw new IOException("Invalid property count: " + propCount);
            }
            Map<String, String> props = new LinkedHashMap<>(propCount);
            for (int p = 0; p < propCount; p++) {
                String k = in.readUTF();
                String v = in.readUTF();
                props.put(k, v);
            }
            palette.add(new BlockStateEntry(blockId, props));
        }
        return palette;
    }

    static void writeVarInt(DataOutputStream out, int value) throws IOException {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }

    static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int shift = 0;
        while (true) {
            byte b = in.readByte();
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
            shift += 7;
            if (shift > 35) {
                throw new IOException("VarInt too long");
            }
        }
    }

    static void writeVarIntArrayBulk(OutputStream out, int[] values) throws IOException {
        byte[] buf = new byte[IO_BUFFER_SIZE];
        int pos = 0;
        int flushThreshold = buf.length - 8;
        for (int v : values) {
            if (pos >= flushThreshold) {
                out.write(buf, 0, pos);
                pos = 0;
            }
            if ((v & ~0x7F) == 0) {
                buf[pos++] = (byte) v;
            } else {
                while ((v & ~0x7F) != 0) {
                    buf[pos++] = (byte) ((v & 0x7F) | 0x80);
                    v >>>= 7;
                }
                buf[pos++] = (byte) v;
            }
        }
        if (pos > 0) {
            out.write(buf, 0, pos);
        }
    }

    static final class LeveledGzipOutputStream extends GZIPOutputStream {
        LeveledGzipOutputStream(OutputStream out, int size, int level) throws IOException {
            super(out, size);
            this.def.setLevel(level);
        }
    }

    /**
     * Unsynchronized buffered input stream with a dedicated tight-loop bulk VarInt reader.
     * Avoids synchronized lock overhead on {@link java.io.BufferedInputStream} and per-byte virtual calls.
     */
    static final class FastBufferedInputStream extends InputStream {
        private final InputStream in;
        private final byte[] buf;
        private int pos;
        private int count;

        FastBufferedInputStream(InputStream in, int size) {
            this.in = in;
            this.buf = new byte[size];
        }

        private void fill() throws IOException {
            pos = 0;
            count = in.read(buf, 0, buf.length);
            if (count < 0) {
                count = 0;
            }
        }

        @Override
        public int read() throws IOException {
            if (pos >= count) {
                fill();
                if (count == 0) return -1;
            }
            return buf[pos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            int avail = count - pos;
            if (avail <= 0) {
                if (len >= buf.length) {
                    return in.read(b, off, len);
                }
                fill();
                avail = count - pos;
                if (avail <= 0) return -1;
            }
            int toCopy = Math.min(avail, len);
            System.arraycopy(buf, pos, b, off, toCopy);
            pos += toCopy;
            return toCopy;
        }

        void readVarIntArrayBulk(int[] dest, int paletteSize) throws IOException {
            final byte[] localBuf = this.buf;
            final int maxValid = paletteSize - 1;
            int localPos = this.pos;
            int localCount = this.count;
            int len = dest.length;

            for (int i = 0; i < len; i++) {
                if (localPos >= localCount) {
                    localPos = 0;
                    localCount = in.read(localBuf, 0, localBuf.length);
                    if (localCount <= 0) {
                        this.pos = 0;
                        this.count = 0;
                        throw new EOFException("Unexpected EOF while reading block indices");
                    }
                }
                byte b = localBuf[localPos++];
                int idx;
                if (b >= 0) {
                    idx = b;
                } else {
                    idx = b & 0x7F;
                    int shift = 7;
                    while (true) {
                        if (localPos >= localCount) {
                            localPos = 0;
                            localCount = in.read(localBuf, 0, localBuf.length);
                            if (localCount <= 0) {
                                this.pos = 0;
                                this.count = 0;
                                throw new EOFException("Unexpected EOF inside multi-byte VarInt");
                            }
                        }
                        byte nb = localBuf[localPos++];
                        idx |= (nb & 0x7F) << shift;
                        if (nb >= 0) {
                            break;
                        }
                        shift += 7;
                        if (shift > 35) {
                            throw new IOException("VarInt too long");
                        }
                    }
                }
                if ((idx | (maxValid - idx)) < 0) {
                    this.pos = localPos;
                    this.count = localCount;
                    throw new IOException("Invalid palette index at " + i + ": " + idx);
                }
                dest[i] = idx;
            }
            this.pos = localPos;
            this.count = localCount;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
