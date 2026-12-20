package com.keepyourbuilding.core.crypto;

/**
 * Client-side portable credential bound to a single schematic ("一图一证").
 */
public final class ClientCredential {
    public int format = 1;
    public String schematicId;
    public String name;
    public String creatorName;
    public int sizeX;
    public int sizeY;
    public int sizeZ;
    public long createdAt;
    public boolean hasNonVanillaBlocks;
    public int nonVanillaBlockCount;
    public String token;
    public String signature;

    public ClientCredential() {
    }

    public ClientCredential(
            String schematicId,
            String name,
            String creatorName,
            int sizeX,
            int sizeY,
            int sizeZ,
            long createdAt,
            boolean hasNonVanillaBlocks,
            int nonVanillaBlockCount,
            String token,
            String signature
    ) {
        this.format = 1;
        this.schematicId = schematicId;
        this.name = name;
        this.creatorName = creatorName;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.createdAt = createdAt;
        this.hasNonVanillaBlocks = hasNonVanillaBlocks;
        this.nonVanillaBlockCount = nonVanillaBlockCount;
        this.token = token;
        this.signature = signature;
    }

    public boolean isValidStructure() {
        return format == 1
                && schematicId != null && !schematicId.isBlank()
                && token != null && !token.isBlank()
                && signature != null && !signature.isBlank();
    }
}
