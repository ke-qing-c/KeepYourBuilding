package com.keepyourbuilding.core.model;

import java.util.List;

public final class UndoSnapshotData {
    private final String schematicId;
    private final int dataVersion;
    private final String mcVersion;
    private final String dimensionId;
    private final int originX;
    private final int originY;
    private final int originZ;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final RotationStep rotation;
    private final MirrorMode mirror;
    private final boolean ignoreAir;
    private final long placedAtMillis;
    private final long undoDeadlineMillis;
    private final String placedByUuid;
    private final String placedByName;
    private final List<BlockStateEntry> palette;
    private final int[] originalBlockIndices;
    private final byte[] placedMask;
    private final List<BlockEntityRecord> originalBlockEntities;
    private final List<EntityRecord> originalEntities;

    public UndoSnapshotData(
            String schematicId,
            int dataVersion,
            String mcVersion,
            String dimensionId,
            int originX,
            int originY,
            int originZ,
            int sizeX,
            int sizeY,
            int sizeZ,
            RotationStep rotation,
            MirrorMode mirror,
            boolean ignoreAir,
            long placedAtMillis,
            long undoDeadlineMillis,
            String placedByUuid,
            String placedByName,
            List<BlockStateEntry> palette,
            int[] originalBlockIndices,
            byte[] placedMask,
            List<BlockEntityRecord> originalBlockEntities,
            List<EntityRecord> originalEntities
    ) {
        this.schematicId = schematicId;
        this.dataVersion = dataVersion;
        this.mcVersion = mcVersion == null ? "unknown" : mcVersion;
        this.dimensionId = dimensionId;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.rotation = rotation;
        this.mirror = mirror;
        this.ignoreAir = ignoreAir;
        this.placedAtMillis = placedAtMillis;
        this.undoDeadlineMillis = undoDeadlineMillis;
        this.placedByUuid = placedByUuid == null ? "" : placedByUuid;
        this.placedByName = placedByName == null ? "" : placedByName;
        this.palette = List.copyOf(palette);
        this.originalBlockIndices = originalBlockIndices;
        this.placedMask = placedMask;
        this.originalBlockEntities = originalBlockEntities == null ? List.of() : List.copyOf(originalBlockEntities);
        this.originalEntities = originalEntities == null ? List.of() : List.copyOf(originalEntities);
    }

    public int indexOf(int x, int y, int z) {
        return (y * sizeZ + z) * sizeX + x;
    }

    public boolean wasPlacedAt(int idx) {
        int byteIndex = idx >>> 3;
        int bit = idx & 7;
        return byteIndex >= 0 && byteIndex < placedMask.length && ((placedMask[byteIndex] & (1 << bit)) != 0);
    }

    public boolean wasPlacedAt(int x, int y, int z) {
        return wasPlacedAt(indexOf(x, y, z));
    }

    public static void setBit(byte[] mask, int idx) {
        mask[idx >>> 3] |= (byte) (1 << (idx & 7));
    }

    public String schematicId() { return schematicId; }
    public int dataVersion() { return dataVersion; }
    public String mcVersion() { return mcVersion; }
    public String dimensionId() { return dimensionId; }
    public int originX() { return originX; }
    public int originY() { return originY; }
    public int originZ() { return originZ; }
    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public int volume() { return originalBlockIndices.length; }
    public RotationStep rotation() { return rotation; }
    public MirrorMode mirror() { return mirror; }
    public boolean ignoreAir() { return ignoreAir; }
    public long placedAtMillis() { return placedAtMillis; }
    public long undoDeadlineMillis() { return undoDeadlineMillis; }
    public String placedByUuid() { return placedByUuid; }
    public String placedByName() { return placedByName; }
    public List<BlockStateEntry> palette() { return palette; }
    public int[] originalBlockIndices() { return originalBlockIndices; }
    public byte[] placedMask() { return placedMask; }
    public List<BlockEntityRecord> originalBlockEntities() { return originalBlockEntities; }
    public List<EntityRecord> originalEntities() { return originalEntities; }
}
