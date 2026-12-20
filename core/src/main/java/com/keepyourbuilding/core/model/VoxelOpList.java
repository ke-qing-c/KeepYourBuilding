package com.keepyourbuilding.core.model;

import java.util.Arrays;

/**
 * Zero-allocation-per-op primitive Structure-of-Arrays (SoA) queue for batched block placement and undo.
 * Uses 10 bytes per queued voxel (vs ~40 bytes for {@code List<int[]>}) with contiguous cache-friendly layout.
 */
public final class VoxelOpList {
    private short[] xs;
    private short[] ys;
    private short[] zs;
    private int[] paletteIndices;
    private int size;

    public VoxelOpList(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        this.xs = new short[cap];
        this.ys = new short[cap];
        this.zs = new short[cap];
        this.paletteIndices = new int[cap];
    }

    public void add(int x, int y, int z, int paletteIndex) {
        int s = this.size;
        if (s == xs.length) {
            grow(s + 1);
        }
        xs[s] = (short) x;
        ys[s] = (short) y;
        zs[s] = (short) z;
        paletteIndices[s] = paletteIndex;
        this.size = s + 1;
    }

    private void grow(int minCapacity) {
        int oldCap = xs.length;
        int newCap = Math.max(minCapacity, oldCap + (oldCap >>> 1));
        xs = Arrays.copyOf(xs, newCap);
        ys = Arrays.copyOf(ys, newCap);
        zs = Arrays.copyOf(zs, newCap);
        paletteIndices = Arrays.copyOf(paletteIndices, newCap);
    }

    public int size() { return size; }
    public boolean isEmpty() { return size == 0; }
    public int x(int i) { return xs[i] & 0xFFFF; }
    public int y(int i) { return ys[i] & 0xFFFF; }
    public int z(int i) { return zs[i] & 0xFFFF; }
    public int paletteIndex(int i) { return paletteIndices[i]; }
}
