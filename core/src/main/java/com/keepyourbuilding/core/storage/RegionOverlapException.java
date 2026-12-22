package com.keepyourbuilding.core.storage;

import java.io.IOException;

/**
 * Thrown when saving a schematic whose selection AABB overlaps an existing locked region
 * in the same world and dimension.
 */
public final class RegionOverlapException extends IOException {
    private final LockedRegion conflict;

    public RegionOverlapException(LockedRegion conflict) {
        super("Selection overlaps locked region '" + conflict.name() + "' at " + conflict.formatBounds());
        this.conflict = conflict;
    }

    public LockedRegion conflict() {
        return conflict;
    }
}
