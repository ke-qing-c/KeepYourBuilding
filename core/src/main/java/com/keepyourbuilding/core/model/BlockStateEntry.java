package com.keepyourbuilding.core.model;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class BlockStateEntry {
    private final String blockId;
    private final Map<String, String> properties;
    private final String canonicalKey;

    public BlockStateEntry(String blockId, Map<String, String> properties) {
        this.blockId = Objects.requireNonNull(blockId, "blockId").trim();
        TreeMap<String, String> sorted = new TreeMap<>();
        if (properties != null) {
            sorted.putAll(properties);
        }
        this.properties = Collections.unmodifiableMap(sorted);
        this.canonicalKey = buildCanonicalKey(this.blockId, this.properties);
    }

    public static BlockStateEntry air() {
        return new BlockStateEntry("minecraft:air", Collections.emptyMap());
    }

    public String blockId() {
        return blockId;
    }

    public Map<String, String> properties() {
        return properties;
    }

    public String canonicalKey() {
        return canonicalKey;
    }

    public boolean isAir() {
        return "minecraft:air".equals(blockId)
                || "minecraft:cave_air".equals(blockId)
                || "minecraft:void_air".equals(blockId);
    }

    public boolean isNonVanilla() {
        int colon = blockId.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        return !"minecraft".equals(blockId.substring(0, colon));
    }

    private static String buildCanonicalKey(String id, Map<String, String> props) {
        if (props.isEmpty()) {
            return id;
        }
        StringBuilder sb = new StringBuilder(id).append('[');
        boolean first = true;
        for (Map.Entry<String, String> entry : props.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        sb.append(']');
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BlockStateEntry that)) return false;
        return canonicalKey.equals(that.canonicalKey);
    }

    @Override
    public int hashCode() {
        return canonicalKey.hashCode();
    }

    @Override
    public String toString() {
        return canonicalKey;
    }
}
