package com.keepyourbuilding.core.model;

public enum RotationStep {
    NONE(0),
    CW_90(90),
    CW_180(180),
    CW_270(270);

    private final int degrees;

    RotationStep(int degrees) {
        this.degrees = degrees;
    }

    public int degrees() {
        return degrees;
    }

    public RotationStep next() {
        return values()[(ordinal() + 1) % values().length];
    }

    public RotationStep previous() {
        return values()[(ordinal() + 3) % values().length];
    }

    public RotationStep inverse() {
        return switch (this) {
            case NONE -> NONE;
            case CW_90 -> CW_270;
            case CW_180 -> CW_180;
            case CW_270 -> CW_90;
        };
    }

    public static RotationStep fromDegrees(int degrees) {
        int normalized = ((degrees % 360) + 360) % 360;
        return switch (normalized) {
            case 90 -> CW_90;
            case 180 -> CW_180;
            case 270 -> CW_270;
            default -> NONE;
        };
    }

    public static RotationStep fromOrdinalSafe(int ord) {
        RotationStep[] vals = values();
        if (ord < 0 || ord >= vals.length) {
            return NONE;
        }
        return vals[ord];
    }
}
