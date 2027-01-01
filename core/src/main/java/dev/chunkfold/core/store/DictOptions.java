package dev.chunkfold.core.store;

/**
 * Parameters for automatic zstd dictionary training during a bulk import
 * ({@link dev.chunkfold.core.world.WorldConverter} / CLI pack).
 *
 * The dictionary is trained once, right after the import, from a uniform sample of the
 * stored payloads; the store is then rewritten with it at the hot compression level. The
 * resulting dictionary is fixed for the lifetime of the store (frames are compressed with it
 * by content codec id {@link Codecs#ZSTD_DICT}).
 *
 * Encoding is skipped when the store's live raw payload is smaller than {@link #minRawBytes},
 * because the dictionary file itself would cost more than it saves on tiny stores.
 */
public record DictOptions(boolean enabled, int sizeBytes, long sampleBudgetBytes, int maxSamples, long minRawBytes) {
    public static final int DEFAULT_SIZE = 110 * 1024;
    public static final long DEFAULT_BUDGET = 64L * 1024 * 1024;
    public static final int DEFAULT_SAMPLES = 4000;
    public static final long DEFAULT_MIN_RAW = 8L * 1024 * 1024;

    public static DictOptions defaults() {
        return new DictOptions(true, DEFAULT_SIZE, DEFAULT_BUDGET, DEFAULT_SAMPLES, DEFAULT_MIN_RAW);
    }

    public static DictOptions disabled() {
        return new DictOptions(false, DEFAULT_SIZE, DEFAULT_BUDGET, DEFAULT_SAMPLES, DEFAULT_MIN_RAW);
    }

    public DictOptions withEnabled(boolean value) {
        return new DictOptions(value, sizeBytes, sampleBudgetBytes, maxSamples, minRawBytes);
    }

    public DictOptions withSize(int value) {
        return new DictOptions(enabled, value, sampleBudgetBytes, maxSamples, minRawBytes);
    }

    public DictOptions withSampleBudget(long value) {
        return new DictOptions(enabled, sizeBytes, value, maxSamples, minRawBytes);
    }

    public DictOptions withMaxSamples(int value) {
        return new DictOptions(enabled, sizeBytes, sampleBudgetBytes, value, minRawBytes);
    }

    public DictOptions withMinRaw(long value) {
        return new DictOptions(enabled, sizeBytes, sampleBudgetBytes, maxSamples, value);
    }
}
