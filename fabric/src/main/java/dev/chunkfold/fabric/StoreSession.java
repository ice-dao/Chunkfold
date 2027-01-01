package dev.chunkfold.fabric;

import dev.chunkfold.core.sem.ChunkContent;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.world.WorldLayout;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One open store shared by every RegionFileStorage (region/entities/poi, all dimensions) of a world. */
public final class StoreSession {
    private final Path worldRoot;
    private final ChunkStore store;
    /**
     * Keys being probed by terrain diffing: reads are hidden (forces the game to generate from
     * scratch) and writes are swallowed so generated copies never overwrite stored originals.
     * Value: "" while generating, afterwards the content hash of the generated chunk.
     */
    private final Map<String, String> probes = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger PROBE_WARNINGS = new java.util.concurrent.atomic.AtomicInteger();

    public StoreSession(Path worldRoot, ChunkStore store) {
        this.worldRoot = worldRoot;
        this.store = store;
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public ChunkStore store() {
        return store;
    }

    public static String key(String dimId, String kind, int x, int z) {
        return WorldLayout.key(dimId, kind, x, z);
    }

    public byte[] get(String key) throws IOException {
        if (probes.containsKey(key)) {
            return null;
        }
        return store.get(key);
    }

    public void put(String key, byte[] raw, long timestamp) throws IOException {
        String probe = probes.get(key);
        if (probe != null) {
            if (!probe.isEmpty() && probe.equals(ChunkContent.hash(raw))) {
                return;
            }
            if (PROBE_WARNINGS.getAndIncrement() < 20) {
                ChunkfoldMod.LOGGER.warn("chunkfold: swallowed write for probe key {} (generated copy must not overwrite stored chunk)", key);
            } else {
                ChunkfoldMod.LOGGER.debug("chunkfold: swallowed write for probe key {}", key);
            }
            return;
        }
        store.put(key, raw, timestamp);
    }

    public void delete(String key) throws IOException {
        if (probes.containsKey(key)) {
            return;
        }
        store.delete(key);
    }

    public void flush() throws IOException {
        store.flush();
    }

    public void close() throws IOException {
        store.close();
    }

    // ------------------------------------------------------------------ diff probes

    public void beginProbe(String key) {
        probes.put(key, "");
    }

    public void setProbeHash(String key, String generatedHash) {
        probes.put(key, generatedHash);
    }

    public void endProbe(String key) {
        probes.remove(key);
    }

    public boolean isProbing(String key) {
        return probes.containsKey(key);
    }
}
