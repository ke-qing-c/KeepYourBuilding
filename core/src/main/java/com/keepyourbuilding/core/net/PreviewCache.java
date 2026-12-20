package com.keepyourbuilding.core.net;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded LRU cache for compressed preview payloads to avoid redundant disk reads and GZIP re-encoding.
 */
public final class PreviewCache {
    private final int maxEntries;
    private final long maxTotalBytes;
    private long currentTotalBytes;
    private final LinkedHashMap<String, byte[]> map;

    public PreviewCache(int maxEntries, long maxTotalBytes) {
        this.maxEntries = Math.max(1, maxEntries);
        this.maxTotalBytes = Math.max(64 * 1024L, maxTotalBytes);
        this.map = new LinkedHashMap<>(16, 0.75f, true);
    }

    public synchronized byte[] get(String key) {
        return map.get(key);
    }

    public synchronized void put(String key, byte[] payload) {
        if (payload == null || payload.length > maxTotalBytes) {
            return;
        }
        byte[] prev = map.put(key, payload);
        if (prev != null) {
            currentTotalBytes -= prev.length;
        }
        currentTotalBytes += payload.length;
        evictIfNeeded();
    }

    public synchronized void invalidateByPrefix(String schematicId) {
        Iterator<Map.Entry<String, byte[]>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, byte[]> e = it.next();
            if (e.getKey().startsWith(schematicId)) {
                currentTotalBytes -= e.getValue().length;
                it.remove();
            }
        }
    }

    public synchronized void clear() {
        map.clear();
        currentTotalBytes = 0;
    }

    private void evictIfNeeded() {
        Iterator<Map.Entry<String, byte[]>> it = map.entrySet().iterator();
        while (it.hasNext() && (map.size() > maxEntries || currentTotalBytes > maxTotalBytes)) {
            Map.Entry<String, byte[]> eldest = it.next();
            currentTotalBytes -= eldest.getValue().length;
            it.remove();
        }
    }
}
