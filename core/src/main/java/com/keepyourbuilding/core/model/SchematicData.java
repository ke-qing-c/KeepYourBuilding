package com.keepyourbuilding.core.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class SchematicData {
    private final int dataVersion;
    private final String mcVersion;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final List<BlockStateEntry> palette;
    private final int[] blockIndices;
    private final List<BlockEntityRecord> blockEntities;
    private final List<EntityRecord> entities;
    private final int nonAirBlockCount;
    private final int nonVanillaBlockCount;
    private final List<String> nonVanillaBlockIds;

    public SchematicData(
            int dataVersion,
            String mcVersion,
            int sizeX,
            int sizeY,
            int sizeZ,
            List<BlockStateEntry> palette,
            int[] blockIndices,
            List<BlockEntityRecord> blockEntities,
            List<EntityRecord> entities
    ) {
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
            throw new IllegalArgumentException("Schematic dimensions must be positive");
        }
        long expectedLong = (long) sizeX * sizeY * sizeZ;
        if (expectedLong > Integer.MAX_VALUE || blockIndices.length != expectedLong) {
            throw new IllegalArgumentException("blockIndices length mismatch");
        }
        this.dataVersion = dataVersion;
        this.mcVersion = mcVersion == null ? "unknown" : mcVersion;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.palette = List.copyOf(palette);
        this.blockIndices = blockIndices;
        this.blockEntities = blockEntities == null ? List.of() : List.copyOf(blockEntities);
        this.entities = entities == null ? List.of() : List.copyOf(entities);

        int paletteSize = this.palette.size();
        boolean[] airPalette = new boolean[paletteSize];
        boolean[] nonVanillaPalette = new boolean[paletteSize];
        boolean anyNonVanillaInPalette = false;
        for (int i = 0; i < paletteSize; i++) {
            BlockStateEntry entry = this.palette.get(i);
            airPalette[i] = entry.isAir();
            if (entry.isNonVanilla()) {
                nonVanillaPalette[i] = true;
                anyNonVanillaInPalette = true;
            }
        }

        // Single-pass validation + non-air count + non-vanilla count
        int nonAir = 0;
        int nonVanillaCount = 0;
        Set<String> nonVanillaSet = anyNonVanillaInPalette ? new LinkedHashSet<>() : Collections.emptySet();
        int maxValid = paletteSize - 1;
        if (!anyNonVanillaInPalette) {
            for (int idx : this.blockIndices) {
                if ((idx | (maxValid - idx)) < 0) {
                    throw new IllegalArgumentException("Palette index out of range: " + idx);
                }
                if (!airPalette[idx]) {
                    nonAir++;
                }
            }
        } else {
            for (int idx : this.blockIndices) {
                if ((idx | (maxValid - idx)) < 0) {
                    throw new IllegalArgumentException("Palette index out of range: " + idx);
                }
                if (!airPalette[idx]) {
                    nonAir++;
                }
                if (nonVanillaPalette[idx]) {
                    nonVanillaCount++;
                    if (nonVanillaSet.size() < 64) {
                        nonVanillaSet.add(this.palette.get(idx).blockId());
                    }
                }
            }
        }
        this.nonAirBlockCount = nonAir;
        this.nonVanillaBlockCount = nonVanillaCount;
        this.nonVanillaBlockIds = nonVanillaSet.isEmpty()
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(nonVanillaSet));
    }

    public int indexOf(int x, int y, int z) {
        return (y * sizeZ + z) * sizeX + x;
    }

    public BlockStateEntry blockAt(int x, int y, int z) {
        return palette.get(blockIndices[indexOf(x, y, z)]);
    }

    public int dataVersion() { return dataVersion; }
    public String mcVersion() { return mcVersion; }
    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public int volume() { return blockIndices.length; }
    public List<BlockStateEntry> palette() { return palette; }
    public int[] blockIndices() { return blockIndices; }
    public List<BlockEntityRecord> blockEntities() { return blockEntities; }
    public List<EntityRecord> entities() { return entities; }
    public int nonVanillaBlockCount() { return nonVanillaBlockCount; }
    public boolean hasNonVanillaBlocks() { return nonVanillaBlockCount > 0; }
    public List<String> nonVanillaBlockIds() { return nonVanillaBlockIds; }
    public int nonAirBlockCount() { return nonAirBlockCount; }
}
