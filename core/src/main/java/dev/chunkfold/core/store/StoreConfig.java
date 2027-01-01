package dev.chunkfold.core.store;

/**
 * Effective store settings; persisted in the manifest so a store always opens with its own settings.
 * flags is the semantic normalization bitmask (see {@link dev.chunkfold.core.sem.ChunkSem}).
 */
public record StoreConfig(long packSizeTarget, int defaultCodec, int defaultLevel, int coldCodec, int coldLevel, int flags) {

    public StoreConfig(long packSizeTarget, int defaultCodec, int defaultLevel, int coldCodec, int coldLevel) {
        this(packSizeTarget, defaultCodec, defaultLevel, coldCodec, coldLevel, 0);
    }

    public static StoreConfig defaults() {
        return new StoreConfig(64L * 1024 * 1024, Codecs.ZSTD, 3, Codecs.ZSTD, 19, 0);
    }

    public StoreConfig withPackSizeTarget(long value) {
        return new StoreConfig(value, defaultCodec, defaultLevel, coldCodec, coldLevel, flags);
    }

    public StoreConfig withDefault(int codec, int level) {
        return new StoreConfig(packSizeTarget, codec, level, coldCodec, coldLevel, flags);
    }

    public StoreConfig withCold(int codec, int level) {
        return new StoreConfig(packSizeTarget, defaultCodec, defaultLevel, codec, level, flags);
    }

    public StoreConfig withFlags(int newFlags) {
        return new StoreConfig(packSizeTarget, defaultCodec, defaultLevel, coldCodec, coldLevel, newFlags);
    }
}
