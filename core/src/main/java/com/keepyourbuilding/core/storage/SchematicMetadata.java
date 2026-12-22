package com.keepyourbuilding.core.storage;

import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;

import java.util.ArrayList;
import java.util.List;

public final class SchematicMetadata {
    public int format = 1;
    public String id;
    public String name;
    public String creatorUuid;
    public String creatorName;
    public long createdAt;

    public String mcVersion;
    public int dataVersion;

    public int sizeX;
    public int sizeY;
    public int sizeZ;
    public int nonAirBlockCount;
    public int blockEntityCount;
    public int entityCount;

    public boolean hasNonVanillaBlocks;
    public int nonVanillaBlockCount;
    public List<String> nonVanillaBlockSamples = new ArrayList<>();

    public String keyHash;
    public long keyIssuedAt;
    public int keyVersion = 1;

    public SchematicState state = SchematicState.UNUSED;

    /**
     * When false, placement reads {@code original.kyb}.
     * After an Undo recaptures live state into {@code active.kyb}, this becomes true
     * while {@code original.kyb} remains preserved as a read-only archive forever.
     */
    public boolean hasActiveRevision = false;

    public int useCount = 0;
    public int undoCount = 0;

    public String lastPlacedByUuid;
    public String lastPlacedByName;
    public long lastPlacedAt;
    public String lastPlacedDimension;
    public int lastPlacedX;
    public int lastPlacedY;
    public int lastPlacedZ;
    public RotationStep lastRotation = RotationStep.NONE;
    public MirrorMode lastMirror = MirrorMode.NONE;
    public boolean lastIgnoreAir = false;
    public long undoDeadline;

    public String sourceWorldId;
    public String sourceDimension;
    public int sourceMinX;
    public int sourceMinY;
    public int sourceMinZ;
    public int sourceMaxX;
    public int sourceMaxY;
    public int sourceMaxZ;
    public boolean sourceRegionLocked = false;
    public PackOnSaveMode packModeUsed = PackOnSaveMode.NONE;
    public boolean packedCleared = false;
    public long revokedAt = 0L;
    public String revokedByName;

    public String lastPlacedWorldId;
    public int lastPlacedSizeX;
    public int lastPlacedSizeY;
    public int lastPlacedSizeZ;

    public boolean isUndoWindowOpen(long nowMillis) {
        return state == SchematicState.USED && undoDeadline > 0 && nowMillis <= undoDeadline;
    }

    public SchematicMetadata copy() {
        SchematicMetadata m = new SchematicMetadata();
        m.format = format;
        m.id = id;
        m.name = name;
        m.creatorUuid = creatorUuid;
        m.creatorName = creatorName;
        m.createdAt = createdAt;
        m.mcVersion = mcVersion;
        m.dataVersion = dataVersion;
        m.sizeX = sizeX;
        m.sizeY = sizeY;
        m.sizeZ = sizeZ;
        m.nonAirBlockCount = nonAirBlockCount;
        m.blockEntityCount = blockEntityCount;
        m.entityCount = entityCount;
        m.hasNonVanillaBlocks = hasNonVanillaBlocks;
        m.nonVanillaBlockCount = nonVanillaBlockCount;
        m.nonVanillaBlockSamples = nonVanillaBlockSamples == null ? new ArrayList<>() : new ArrayList<>(nonVanillaBlockSamples);
        m.keyHash = keyHash;
        m.keyIssuedAt = keyIssuedAt;
        m.keyVersion = keyVersion;
        m.state = state;
        m.hasActiveRevision = hasActiveRevision;
        m.useCount = useCount;
        m.undoCount = undoCount;
        m.lastPlacedByUuid = lastPlacedByUuid;
        m.lastPlacedByName = lastPlacedByName;
        m.lastPlacedAt = lastPlacedAt;
        m.lastPlacedDimension = lastPlacedDimension;
        m.lastPlacedX = lastPlacedX;
        m.lastPlacedY = lastPlacedY;
        m.lastPlacedZ = lastPlacedZ;
        m.lastRotation = lastRotation;
        m.lastMirror = lastMirror;
        m.lastIgnoreAir = lastIgnoreAir;
        m.undoDeadline = undoDeadline;
        m.sourceWorldId = sourceWorldId;
        m.sourceDimension = sourceDimension;
        m.sourceMinX = sourceMinX;
        m.sourceMinY = sourceMinY;
        m.sourceMinZ = sourceMinZ;
        m.sourceMaxX = sourceMaxX;
        m.sourceMaxY = sourceMaxY;
        m.sourceMaxZ = sourceMaxZ;
        m.sourceRegionLocked = sourceRegionLocked;
        m.packModeUsed = packModeUsed == null ? PackOnSaveMode.NONE : packModeUsed;
        m.packedCleared = packedCleared;
        m.revokedAt = revokedAt;
        m.revokedByName = revokedByName;
        m.lastPlacedWorldId = lastPlacedWorldId;
        m.lastPlacedSizeX = lastPlacedSizeX;
        m.lastPlacedSizeY = lastPlacedSizeY;
        m.lastPlacedSizeZ = lastPlacedSizeZ;
        return m;
    }
}
