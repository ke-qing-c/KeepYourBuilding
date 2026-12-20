package com.keepyourbuilding.core.model;

import java.util.Arrays;
import java.util.Objects;

public record BlockEntityRecord(int x, int y, int z, String blockEntityId, byte[] nbtBytes) {
    public BlockEntityRecord {
        Objects.requireNonNull(blockEntityId, "blockEntityId");
        nbtBytes = nbtBytes == null ? new byte[0] : Arrays.copyOf(nbtBytes, nbtBytes.length);
    }

    @Override
    public byte[] nbtBytes() {
        return Arrays.copyOf(nbtBytes, nbtBytes.length);
    }
}
