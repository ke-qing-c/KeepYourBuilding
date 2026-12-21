package com.keepyourbuilding.core.model;

/**
 * Deterministic mirror-then-rotate transform matching vanilla Minecraft's Mirror and Rotation axes.
 */
public final class SchematicTransform {
    private SchematicTransform() {
    }

    public record IntVec3(int x, int y, int z) {
    }

    public record DoubleVec3(double x, double y, double z) {
    }

    public static IntVec3 transformedSize(int sizeX, int sizeY, int sizeZ, RotationStep rotation) {
        return switch (rotation) {
            case CW_90, CW_270 -> new IntVec3(sizeZ, sizeY, sizeX);
            case NONE, CW_180 -> new IntVec3(sizeX, sizeY, sizeZ);
        };
    }

    public static IntVec3 transformBlock(
            int x, int y, int z,
            int sizeX, int sizeZ,
            MirrorMode mirror,
            RotationStep rotation
    ) {
        int mx = (mirror == MirrorMode.FRONT_BACK) ? (sizeX - 1 - x) : x;
        int mz = (mirror == MirrorMode.LEFT_RIGHT) ? (sizeZ - 1 - z) : z;

        return switch (rotation) {
            case NONE -> new IntVec3(mx, y, mz);
            case CW_90 -> new IntVec3(sizeZ - 1 - mz, y, mx);
            case CW_180 -> new IntVec3(sizeX - 1 - mx, y, sizeZ - 1 - mz);
            case CW_270 -> new IntVec3(mz, y, sizeX - 1 - mx);
        };
    }

    /**
     * Allocation-free inverse mapping from transformed output voxel coordinates back to the
     * source schematic flat block index {@code (ty * srcSizeZ + sz) * srcSizeX + sx}.
     */
    public static int inverseTransformBlockIndex(
            int tx, int ty, int tz,
            int srcSizeX, int srcSizeZ,
            MirrorMode mirror,
            RotationStep rotation
    ) {
        int mx;
        int mz;
        switch (rotation) {
            case NONE -> {
                mx = tx;
                mz = tz;
            }
            case CW_90 -> {
                mx = tz;
                mz = srcSizeZ - 1 - tx;
            }
            case CW_180 -> {
                mx = srcSizeX - 1 - tx;
                mz = srcSizeZ - 1 - tz;
            }
            case CW_270 -> {
                mx = srcSizeX - 1 - tz;
                mz = tx;
            }
            default -> {
                mx = tx;
                mz = tz;
            }
        }
        int sx = (mirror == MirrorMode.FRONT_BACK) ? (srcSizeX - 1 - mx) : mx;
        int sz = (mirror == MirrorMode.LEFT_RIGHT) ? (srcSizeZ - 1 - mz) : mz;
        return (ty * srcSizeZ + sz) * srcSizeX + sx;
    }

    public static DoubleVec3 transformEntityPos(
            double x, double y, double z,
            int sizeX, int sizeZ,
            MirrorMode mirror,
            RotationStep rotation
    ) {
        double mx = (mirror == MirrorMode.FRONT_BACK) ? (sizeX - x) : x;
        double mz = (mirror == MirrorMode.LEFT_RIGHT) ? (sizeZ - z) : z;

        return switch (rotation) {
            case NONE -> new DoubleVec3(mx, y, mz);
            case CW_90 -> new DoubleVec3(sizeZ - mz, y, mx);
            case CW_180 -> new DoubleVec3(sizeX - mx, y, sizeZ - mz);
            case CW_270 -> new DoubleVec3(mz, y, sizeX - mx);
        };
    }

    public static float transformYaw(float yaw, MirrorMode mirror, RotationStep rotation) {
        float y = yaw;
        if (mirror == MirrorMode.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == MirrorMode.FRONT_BACK) {
            y = -y;
        }
        y += rotation.degrees();
        y = y % 360.0f;
        if (y >= 180.0f) {
            y -= 360.0f;
        } else if (y < -180.0f) {
            y += 360.0f;
        }
        return y;
    }
}
