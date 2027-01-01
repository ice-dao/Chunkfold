package dev.chunkfold.core.store;

import java.util.Map;

/**
 * Live record statistics of a store.
 * byCodec: codec id -> {count, rawBytes, payloadBytes, frameBytes}.
 */
public record StoreStats(int liveKeys, int packs, long packFileBytes, long liveRawBytes,
                         long livePayloadBytes, long liveStoredBytes, Map<Integer, long[]> byCodec) {
}
