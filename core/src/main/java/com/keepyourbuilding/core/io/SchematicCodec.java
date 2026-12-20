package com.keepyourbuilding.core.io;

import com.keepyourbuilding.core.KybConstants;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.SchematicData;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Version-agnostic GZIP binary codec for {@link SchematicData}.
 * Uses VarInt + palette indexing so even 128x256x128 schematics compress tightly.
 */
public final class SchematicCodec {
    private static final int MAX_PALETTE_SIZE = 1_000_000;
    private static final int MAX_VOLUME = 32_000_000;

    private SchematicCodec() {
    }

    public static byte[] encode(SchematicData data) throws IOException {
        return encodeInternal(data, true);
    }

    /**
     * Strips BlockEntity NBT and Entities so preview payloads sent to clients are small and leak-free.
     */
    public static byte[] encodePreviewOnly(SchematicData data) throws IOException {
        return encodeInternal(data, false);
    }

    public static void writeToFile(Path path, SchematicData data) throws IOException {
        byte[] bytes = encode(data);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
    }

    public static SchematicData readFromFile(Path path) throws IOException {
        return decode(Files.readAllBytes(path));
    }

    private static byte[] encodeInternal(SchematicData data, boolean includeNbtAndEntities) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzip))) {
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
            for (int idx : indices) {
                writeVarInt(out, idx);
            }

            if (includeNbtAndEntities) {
                List<BlockEntityRecord> blockEntities = data.blockEntities();
                out.writeInt(blockEntities.size());
                for (BlockEntityRecord be : blockEntities) {
                    out.writeInt(be.x());
                    out.writeInt(be.y());
                    out.writeInt(be.z());
                    out.writeUTF(be.blockEntityId());
                    byte[] nbt = be.nbtBytes();
                    out.writeInt(nbt.length);
                    out.write(nbt);
                }

                List<EntityRecord> entities = data.entities();
                out.writeInt(entities.size());
                for (EntityRecord ent : entities) {
                    out.writeDouble(ent.x());
                    out.writeDouble(ent.y());
                    out.writeDouble(ent.z());
                    out.writeUTF(ent.entityId());
                    byte[] nbt = ent.nbtBytes();
                    out.writeInt(nbt.length);
                    out.write(nbt);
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
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes));
             DataInputStream in = new DataInputStream(new BufferedInputStream(gzip))) {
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
            for (int i = 0; i < len; i++) {
                int idx = readVarInt(in);
                if (idx < 0 || idx >= palette.size()) {
                    throw new IOException("Invalid palette index at " + i + ": " + idx);
                }
                indices[i] = idx;
            }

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
}
