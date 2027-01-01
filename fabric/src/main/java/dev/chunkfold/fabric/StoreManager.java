package dev.chunkfold.fabric;

import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.world.WorldLayout;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Maps RegionFileStorage folders to store sessions. A world that was converted
 * has &lt;world&gt;/chunkfold/manifest.cfold; for such worlds every region folder
 * (region/entities/poi of any dimension) resolves to the same shared session.
 */
public final class StoreManager {
    private static final Logger LOGGER = ChunkfoldMod.LOGGER;
    private static final Object NONE = new Object();
    private static final Map<Path, Object> FOLDER_SESSIONS = new ConcurrentHashMap<>();
    /** One session (and one ChunkStore) per world root; every region folder of a world shares it. */
    private static final Map<Path, StoreSession> WORLD_SESSIONS = new ConcurrentHashMap<>();
    private static final Set<StoreSession> ACTIVE = ConcurrentHashMap.newKeySet();

    private StoreManager() {
    }

    public static StoreSession forFolder(Path folder) {
        Path f = folder.toAbsolutePath().normalize();
        Object cached = FOLDER_SESSIONS.get(f);
        if (cached != null) {
            return cached == NONE ? null : (StoreSession) cached;
        }
        Path root = worldRootOf(f);
        StoreSession session = root == null ? null : WORLD_SESSIONS.get(root);
        if (session == null && root != null) {
            synchronized (WORLD_SESSIONS) {
                session = WORLD_SESSIONS.get(root);
                if (session == null) {
                    Path storeDir = root.resolve(WorldLayout.STORE_DIR_NAME);
                    if (Files.isRegularFile(storeDir.resolve("manifest.cfold"))) {
                        try {
                            ChunkStore store = ChunkStore.open(storeDir);
                            session = new StoreSession(root, store);
                            ACTIVE.add(session);
                            WORLD_SESSIONS.put(root, session);
                            for (String w : store.warnings()) {
                                LOGGER.warn("chunkfold store warning: {}", w);
                            }
                        } catch (Exception e) {
                            LOGGER.error("chunkfold: failed to open store at {}", storeDir, e);
                        }
                    }
                }
            }
        }
        FOLDER_SESSIONS.put(f, session == null ? NONE : session);
        return session;
    }

    /** Derives the world root from a region folder like &lt;root&gt;/region, &lt;root&gt;/DIM-1/poi, &lt;root&gt;/dimensions/ns/id/entities. */
    public static Path worldRootOf(Path folder) {
        Path kindDir = folder.toAbsolutePath().normalize();
        Path dimDir = kindDir.getParent();
        if (dimDir == null) {
            return null;
        }
        String dimName = nameOf(dimDir);
        if ("DIM-1".equals(dimName) || "DIM1".equals(dimName)) {
            return dimDir.getParent();
        }
        Path maybeNamespace = dimDir.getParent();
        Path maybeDimensions = maybeNamespace == null ? null : maybeNamespace.getParent();
        if (maybeDimensions != null && "dimensions".equals(nameOf(maybeDimensions))) {
            return maybeDimensions.getParent();
        }
        return dimDir;
    }

    private static String nameOf(Path p) {
        Path n = p.getFileName();
        return n == null ? "" : n.toString();
    }

    /** Registers a freshly opened store for every region folder of the world (called after conversion). */
    public static StoreSession activate(Path worldRoot) throws IOException {
        Path root = worldRoot.toAbsolutePath().normalize();
        ChunkStore store = ChunkStore.open(root.resolve(WorldLayout.STORE_DIR_NAME));
        StoreSession session = new StoreSession(root, store);
        ACTIVE.add(session);
        WORLD_SESSIONS.put(root, session);
        for (WorldLayout.Dim dim : WorldLayout.existingDimensions(root)) {
            Path dimDir = WorldLayout.dimDir(root, dim.name());
            for (String kind : WorldLayout.KINDS) {
                FOLDER_SESSIONS.put(dimDir.resolve(kind).toAbsolutePath().normalize(), session);
            }
        }
        // seed the world root as well so a later folder that did not exist yet still resolves
        FOLDER_SESSIONS.put(root.resolve("region").toAbsolutePath().normalize(), session);
        return session;
    }

    public static void flushAll() {
        for (StoreSession s : ACTIVE) {
            try {
                s.flush();
            } catch (IOException e) {
                LOGGER.error("chunkfold: flush failed for {}", s.worldRoot(), e);
            }
        }
    }

    public static void closeAll() {
        for (StoreSession s : ACTIVE) {
            try {
                s.close();
            } catch (IOException e) {
                LOGGER.error("chunkfold: close failed for {}", s.worldRoot(), e);
            }
        }
        ACTIVE.clear();
        FOLDER_SESSIONS.clear();
        WORLD_SESSIONS.clear();
    }
}
