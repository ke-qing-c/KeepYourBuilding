package com.keepyourbuilding.core.model;

import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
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

    public boolean hasNbt() {
        return nbtBytes.length > 0;
    }

    public int nbtLength() {
        return nbtBytes.length;
    }

    public InputStream nbtInputStream() {
        return new ByteArrayInputStream(nbtBytes);
    }

    public void writeNbtTo(DataOutputStream out) throws IOException {
        out.writeInt(nbtBytes.length);
        if (nbtBytes.length > 0) {
            out.write(nbtBytes);
        }
    }
}
