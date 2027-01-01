package dev.chunkfold.fabric;

import dev.chunkfold.fabric.RegionStorageCacheAccess;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks live vanilla RegionFileStorage instances so their cached region files can be closed before conversion. */
public final class StorageRegistry {
    private static final Set<RegionFileStorage> STORAGES = ConcurrentHashMap.newKeySet();

    private StorageRegistry() {
    }

    public static void register(RegionFileStorage storage) {
        STORAGES.add(storage);
    }

    public static void dropAllCaches() {
        for (RegionFileStorage storage : STORAGES) {
            try {
                ((RegionStorageCacheAccess) (Object) storage).chunkfold$dropCaches();
            } catch (Exception e) {
                ChunkfoldMod.LOGGER.warn("chunkfold: failed to drop vanilla region caches", e);
            }
        }
    }
}
