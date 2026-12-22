package com.keepyourbuilding.core.storage;

/**
 * Immutable axis-aligned world region locked by an active saved schematic or an open 7-day Undo window.
 */
public record LockedRegion(
        String schematicId,
        String name,
        String ownerName,
        String worldId,
        String dimensionId,
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        Kind kind
) {
    public enum Kind {
        SAVED_SOURCE,
        ACTIVE_UNDO
    }

    public boolean intersects(String dim, int ax0, int ay0, int az0, int ax1, int ay1, int az1) {
        if (dimensionId == null || !dimensionId.equals(dim)) {
            return false;
        }
        return minX <= ax1 && maxX >= ax0
                && minY <= ay1 && maxY >= ay0
                && minZ <= az1 && maxZ >= az0;
    }

    public String formatBounds() {
        return "(" + minX + "," + minY + "," + minZ + ") ~ (" + maxX + "," + maxY + "," + maxZ + ")";
    }
}
