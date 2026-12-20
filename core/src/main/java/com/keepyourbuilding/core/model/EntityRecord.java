package com.keepyourbuilding.core.model;

import java.util.Arrays;
import java.util.Objects;

public record EntityRecord(double x, double y, double z, String entityId, byte[] nbtBytes) {
    public EntityRecord {
        Objects.requireNonNull(entityId, "entityId");
        nbtBytes = nbtBytes == null ? new byte[0] : Arrays.copyOf(nbtBytes, nbtBytes.length);
    }

    @Override
    public byte[] nbtBytes() {
        return Arrays.copyOf(nbtBytes, nbtBytes.length);
    }
}
