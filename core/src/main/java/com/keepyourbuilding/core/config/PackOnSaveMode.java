package com.keepyourbuilding.core.config;

/**
 * Controls how the server packs the source region immediately upon saving a schematic.
 */
public enum PackOnSaveMode {
    /**
     * Clears captured non-blacklisted blocks, container contents, and entities with zero drops.
     */
    FULL_CLEAR,

    /**
     * Clears container contents and captured entities while keeping the block shell intact.
     */
    CLEAR_CONTAINERS_AND_ENTITIES,

    /**
     * Leaves the source region untouched (legacy copy behavior; still respects overlap lock if enabled).
     */
    NONE
}
