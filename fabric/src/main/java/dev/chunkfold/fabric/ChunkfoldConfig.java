package dev.chunkfold.fabric;

import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.DictOptions;
import dev.chunkfold.core.store.StoreConfig;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Minimal properties config at config/chunkfold.properties.
 * Only used when a world is converted; once converted, the store manifest carries its own config.
 */
public final class ChunkfoldConfig {
    /** Strip light/heightmaps by default; section dedup measured as a net loss on 1.21 terrain, opt-in only. */
    public static final int DEFAULT_SEMANTIC_FLAGS = ChunkSem.STRIP_LIGHT | ChunkSem.STRIP_HEIGHTMAPS;

    private static volatile ChunkfoldConfig instance;

    private final int semanticFlags;
    private final boolean trainDictionary;
    private final int dictSizeKb;
    private final long dictBudgetMb;
    private final int dictSamples;
    private final long dictMinRawMb;

    private ChunkfoldConfig(int semanticFlags, boolean trainDictionary, int dictSizeKb, long dictBudgetMb,
                          int dictSamples, long dictMinRawMb) {
        this.semanticFlags = semanticFlags;
        this.trainDictionary = trainDictionary;
        this.dictSizeKb = dictSizeKb;
        this.dictBudgetMb = dictBudgetMb;
        this.dictSamples = dictSamples;
        this.dictMinRawMb = dictMinRawMb;
    }

    public int semanticFlags() {
        return semanticFlags;
    }

    public boolean trainDictionary() {
        return trainDictionary;
    }

    public StoreConfig storeConfig() {
        return StoreConfig.defaults().withFlags(semanticFlags & ChunkSem.ALL);
    }

    /** Automatic zstd dictionary training settings applied by /chunkfold convert. */
    public DictOptions dictOptions() {
        return new DictOptions(trainDictionary, dictSizeKb * 1024, dictBudgetMb * 1024L * 1024L,
                dictSamples, dictMinRawMb * 1024L * 1024L);
    }

    public static ChunkfoldConfig get() {
        ChunkfoldConfig c = instance;
        if (c == null) {
            c = load();
            instance = c;
        }
        return c;
    }

    private static ChunkfoldConfig load() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("chunkfold.properties");
        Properties props = new Properties();
        try {
            if (Files.isRegularFile(file)) {
                try (InputStream in = Files.newInputStream(file)) {
                    props.load(in);
                }
            } else {
                Files.createDirectories(file.getParent());
                props.setProperty("semanticFlags", "light,heightmaps");
                props.setProperty("trainDictionary", "true");
                props.setProperty("dictSizeKb", String.valueOf(DictOptions.DEFAULT_SIZE / 1024));
                props.setProperty("dictBudgetMb", String.valueOf(DictOptions.DEFAULT_BUDGET / 1024 / 1024));
                props.setProperty("dictSamples", String.valueOf(DictOptions.DEFAULT_SAMPLES));
                props.setProperty("dictMinRawMb", String.valueOf(DictOptions.DEFAULT_MIN_RAW / 1024 / 1024));
                try (OutputStream out = Files.newOutputStream(file)) {
                    props.store(out, "chunkfold: applied when converting a world. semanticFlags: dedup, light, heightmaps, all or bitmask. "
                            + "trainDictionary/dict*: zstd dictionary trained once on import (dict files smaller than dictMinRawMb are skipped)");
                }
            }
        } catch (IOException e) {
            ChunkfoldMod.LOGGER.warn("chunkfold: could not read {}, using defaults: {}", file, e.getMessage());
        }
        int flags;
        try {
            flags = ChunkSem.parseFlags(props.getProperty("semanticFlags", "light,heightmaps"));
        } catch (RuntimeException e) {
            ChunkfoldMod.LOGGER.warn("chunkfold: invalid semanticFlags in {}, using defaults: {}", file, e.getMessage());
            flags = DEFAULT_SEMANTIC_FLAGS;
        }
        boolean trainDict;
        int dictSizeKb;
        long dictBudgetMb;
        int dictSamples;
        long dictMinRawMb;
        try {
            trainDict = Boolean.parseBoolean(props.getProperty("trainDictionary", "true").trim());
            dictSizeKb = Integer.parseInt(props.getProperty("dictSizeKb", String.valueOf(DictOptions.DEFAULT_SIZE / 1024)).trim());
            dictBudgetMb = Long.parseLong(props.getProperty("dictBudgetMb", String.valueOf(DictOptions.DEFAULT_BUDGET / 1024 / 1024)).trim());
            dictSamples = Integer.parseInt(props.getProperty("dictSamples", String.valueOf(DictOptions.DEFAULT_SAMPLES)).trim());
            dictMinRawMb = Long.parseLong(props.getProperty("dictMinRawMb", String.valueOf(DictOptions.DEFAULT_MIN_RAW / 1024 / 1024)).trim());
            if (dictSizeKb < 1 || dictBudgetMb < 1 || dictSamples < 8 || dictMinRawMb < 0) {
                throw new IllegalArgumentException("dictionary settings out of range");
            }
        } catch (RuntimeException e) {
            ChunkfoldMod.LOGGER.warn("chunkfold: invalid dictionary settings in {}, using defaults: {}", file, e.getMessage());
            DictOptions d = DictOptions.defaults();
            trainDict = d.enabled();
            dictSizeKb = d.sizeBytes() / 1024;
            dictBudgetMb = d.sampleBudgetBytes() / 1024 / 1024;
            dictSamples = d.maxSamples();
            dictMinRawMb = d.minRawBytes() / 1024 / 1024;
        }
        ChunkfoldMod.LOGGER.info("chunkfold: config {} semanticFlags={} ({}), trainDictionary={} ({} KB, minRaw {} MB)",
                file, flags, ChunkSem.flagsName(flags), trainDict, dictSizeKb, dictMinRawMb);
        return new ChunkfoldConfig(flags, trainDict, dictSizeKb, dictBudgetMb, dictSamples, dictMinRawMb);
    }
}
