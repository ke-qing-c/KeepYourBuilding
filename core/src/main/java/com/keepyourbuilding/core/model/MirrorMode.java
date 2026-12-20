package com.keepyourbuilding.core.model;

/**
 * Mirrors match Minecraft's {@code Mirror}:
 * - LEFT_RIGHT flips Z (North <-> South)
 * - FRONT_BACK flips X (East <-> West)
 */
public enum MirrorMode {
    NONE,
    LEFT_RIGHT,
    FRONT_BACK;

    public MirrorMode next() {
        return values()[(ordinal() + 1) % values().length];
    }

    public static MirrorMode fromOrdinalSafe(int ord) {
        MirrorMode[] vals = values();
        if (ord < 0 || ord >= vals.length) {
            return NONE;
        }
        return vals[ord];
    }
}
