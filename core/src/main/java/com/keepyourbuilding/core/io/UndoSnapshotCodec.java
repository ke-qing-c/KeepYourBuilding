package com.keepyourbuilding.core.io;

import com.keepyourbuilding.core.KybConstants;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.UndoSnapshotData;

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
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class UndoSnapshotCodec {
    private static final int MAX_VOLUME = 32_000_000;

    private UndoSnapshotCodec() {
    }

    public static byte[] encode(UndoSnapshotData data) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzip))) {
            out.writeInt(KybConstants.UNDO_MAGIC);
            out.writeInt(KybConstants.UNDO_FORMAT_VERSION);
            out.writeUTF(data.schematicId());
            out.writeInt(data.dataVersion());
            out.writeUTF(data.mcVersion());
            out.writeUTF(data.dimensionId());
            out.writeInt(data.originX());
            out.writeInt(data.originY());
            out.writeInt(data.originZ());
            out.writeInt(data.sizeX());
            out.writeInt(data.sizeY());
            out.writeInt(data.sizeZ());
            out.writeByte(data.rotation().ordinal());
            out.writeByte(data.mirror().ordinal());
            out.writeBoolean(data.ignoreAir());
            out.writeLong(data.placedAtMillis());
            out.writeLong(data.undoDeadlineMillis());
            out.writeUTF(data.placedByUuid());
            out.writeUTF(data.placedByName());

            SchematicCodec.writePalette(out, data.palette());

            int[] indices = data.originalBlockIndices();
            SchematicCodec.writeVarInt(out, indices.length);
            for (int idx : indices) {
                SchematicCodec.writeVarInt(out, idx);
            }

            byte[] mask = data.placedMask();
            out.writeInt(mask.length);
            out.write(mask);

            List<BlockEntityRecord> blockEntities = data.originalBlockEntities();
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

            List<EntityRecord> entities = data.originalEntities();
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
            out.flush();
        }
        return baos.toByteArray();
    }

    public static UndoSnapshotData decode(byte[] bytes) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes));
             DataInputStream in = new DataInputStream(new BufferedInputStream(gzip))) {
            int magic = in.readInt();
            if (magic != KybConstants.UNDO_MAGIC) {
                throw new IOException("Invalid KYB undo magic: 0x" + Integer.toHexString(magic));
            }
            int formatVersion = in.readInt();
            if (formatVersion != KybConstants.UNDO_FORMAT_VERSION) {
                throw new IOException("Unsupported KYB undo format version: " + formatVersion);
            }
            String schematicId = in.readUTF();
            int dataVersion = in.readInt();
            String mcVersion = in.readUTF();
            String dimensionId = in.readUTF();
            int originX = in.readInt();
            int originY = in.readInt();
            int originZ = in.readInt();
            int sizeX = in.readInt();
            int sizeY = in.readInt();
            int sizeZ = in.readInt();
            long volume = (long) sizeX * sizeY * sizeZ;
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || volume > MAX_VOLUME) {
                throw new IOException("Invalid undo snapshot dimensions");
            }
            RotationStep rotation = RotationStep.fromOrdinalSafe(in.readByte());
            MirrorMode mirror = MirrorMode.fromOrdinalSafe(in.readByte());
            boolean ignoreAir = in.readBoolean();
            long placedAt = in.readLong();
            long deadline = in.readLong();
            String placedByUuid = in.readUTF();
            String placedByName = in.readUTF();

            List<BlockStateEntry> palette = SchematicCodec.readPalette(in);
            int len = SchematicCodec.readVarInt(in);
            if (len != volume) {
                throw new IOException("Undo block array length mismatch");
            }
            int[] indices = new int[len];
            for (int i = 0; i < len; i++) {
                int idx = SchematicCodec.readVarInt(in);
                if (idx < 0 || idx >= palette.size()) {
                    throw new IOException("Undo palette index out of range");
                }
                indices[i] = idx;
            }

            int maskLen = in.readInt();
            int expectedMaskLen = (len + 7) >>> 3;
            if (maskLen != expectedMaskLen) {
                throw new IOException("Undo placedMask length mismatch");
            }
            byte[] mask = in.readNBytes(maskLen);
            if (mask.length != maskLen) {
                throw new IOException("Unexpected EOF reading placedMask");
            }

            int beCount = in.readInt();
            List<BlockEntityRecord> blockEntities = new ArrayList<>(Math.max(0, beCount));
            for (int i = 0; i < beCount; i++) {
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                String id = in.readUTF();
                int nbtLen = in.readInt();
                byte[] nbt = in.readNBytes(nbtLen);
                blockEntities.add(new BlockEntityRecord(x, y, z, id, nbt));
            }

            int entityCount = in.readInt();
            List<EntityRecord> entities = new ArrayList<>(Math.max(0, entityCount));
            for (int i = 0; i < entityCount; i++) {
                double x = in.readDouble();
                double y = in.readDouble();
                double z = in.readDouble();
                String id = in.readUTF();
                int nbtLen = in.readInt();
                byte[] nbt = in.readNBytes(nbtLen);
                entities.add(new EntityRecord(x, y, z, id, nbt));
            }

            return new UndoSnapshotData(
                    schematicId, dataVersion, mcVersion, dimensionId,
                    originX, originY, originZ, sizeX, sizeY, sizeZ,
                    rotation, mirror, ignoreAir, placedAt, deadline,
                    placedByUuid, placedByName, palette, indices, mask,
                    blockEntities, entities
            );
        }
    }

    public static void writeToFile(Path path, UndoSnapshotData data) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, encode(data));
    }

    public static UndoSnapshotData readFromFile(Path path) throws IOException {
        return decode(Files.readAllBytes(path));
    }
}
