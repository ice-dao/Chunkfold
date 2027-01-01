package dev.chunkfold.fabric;

import java.io.IOException;

/** Implemented by RegionFileStorageMixin so the converter can close and clear vanilla region caches. */
public interface RegionStorageCacheAccess {
    void chunkfold$dropCaches() throws IOException;
}
