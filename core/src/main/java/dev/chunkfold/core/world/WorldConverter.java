package dev.chunkfold.core.world;

import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.DictOptions;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreStats;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Offline world conversion: Anvil folders (region/entities/poi across all
 * dimensions) -> chunkfold store, then moves the original folders into
 * chunkfold/backup/anvil-&lt;timestamp&gt;/ so they act as the export baseline.
 * No Minecraft classes involved; the Fabric command calls this on the server thread.
 */
public final class WorldConverter {
    public record Result(long records, long rawBytes, long storeBytes, long elapsedMs,
                         Path worldRoot, Path storeDir, Path backupDir, Map<String, long[]> perDimKind,
                         boolean dictionaryTrained, int dictBytes, long dictSamples, String dictionaryNote) {
    }

    private WorldConverter() {
    }

    public static Result convert(Path worldDir, Consumer<String> log) throws IOException {
        return convert(worldDir, StoreConfig.defaults(), DictOptions.defaults(), log);
    }

    public static Result convert(Path worldDir, StoreConfig cfg, Consumer<String> log) throws IOException {
        return convert(worldDir, cfg, DictOptions.defaults(), log);
    }

    public static Result convert(Path worldDir, StoreConfig cfg, DictOptions dictOpts, Consumer<String> log) throws IOException {
        StoreConfig effective = cfg == null ? StoreConfig.defaults() : cfg;
        DictOptions effectiveDict = dictOpts == null ? DictOptions.defaults() : dictOpts;
        Path root = worldDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("world directory not found: " + root);
        }
        Path storeDir = root.resolve(WorldLayout.STORE_DIR_NAME);
        if (Files.exists(storeDir.resolve("manifest.cfold"))) {
            throw new IOException("world already uses chunkfold: " + root);
        }
        if (Files.exists(storeDir)) {
            throw new IOException("store directory already exists, remove it first: " + storeDir);
        }
        long t0 = System.currentTimeMillis();
        ChunkStore store = null;
        boolean created = false;
        try {
            store = ChunkStore.create(storeDir, effective);
            created = true;
            Map<String, long[]> per = new LinkedHashMap<>();
            long records = 0;
            long raw = 0;
            long errors = 0;
            List<String> samples = new ArrayList<>();
            for (WorldLayout.Dim dim : WorldLayout.existingDimensions(root)) {
                for (String kind : WorldLayout.KINDS) {
                    Path dir = WorldLayout.dimDir(root, dim.name()).resolve(kind);
                    if (!Files.isDirectory(dir)) {
                        continue;
                    }
                    for (Path file : listMca(dir)) {
                        int[] c = RegionFiles.parseCoords(file);
                        if (c == null) {
                            errors++;
                            if (samples.size() < 20) {
                                samples.add(file.getFileName() + ": not r.<x>.<z>.mca");
                            }
                            continue;
                        }
                        RegionFileReader.Result r = RegionFileReader.read(file, c[0], c[1]);
                        for (String err : r.errors()) {
                            errors++;
                            if (samples.size() < 20) {
                                samples.add(file.getFileName() + ": " + err);
                            }
                        }
                        for (RegionChunk ch : r.chunks()) {
                            int gx = c[0] * 32 + ch.localX();
                            int gz = c[1] * 32 + ch.localZ();
                            store.put(WorldLayout.key(dim.name(), kind, gx, gz), ch.nbt(), ch.timestamp());
                            records++;
                            raw += ch.nbt().length;
                            long[] a = per.computeIfAbsent(dim.name() + "/" + kind, k -> new long[2]);
                            a[0]++;
                            a[1] += ch.nbt().length;
                        }
                    }
                }
            }
            if (errors > 0) {
                throw new IOException("conversion aborted: " + errors + " unreadable chunk(s)/file(s), world left untouched; samples: " + samples);
            }
            store.flush();

            // Automatic dictionary pass: train once on a uniform sample of the imported payloads,
            // then rewrite the store with it so every initial frame is dictionary compressed.
            // Any failure here is non fatal: the plain import is already complete and valid.
            boolean dictionaryTrained = false;
            int dictBytes = 0;
            long dictSamples = 0;
            String dictNote = "";
            if (effectiveDict.enabled() && records > 0 && effective.defaultCodec() == dev.chunkfold.core.store.Codecs.ZSTD) {
                StoreStats pre = store.stats();
                if (pre.liveRawBytes() < effectiveDict.minRawBytes()) {
                    dictNote = "skipped: live raw " + pre.liveRawBytes() + " B < minRaw " + effectiveDict.minRawBytes() + " B";
                    if (log != null) {
                        log.accept("dictionary training " + dictNote);
                    }
                } else {
                    try {
                        ChunkStore.DictResult dr = store.trainDict(effectiveDict.sizeBytes(),
                                effectiveDict.sampleBudgetBytes(), Math.max(8, effectiveDict.maxSamples()));
                        ChunkStore.CompactResult cr = store.compact(effective.defaultLevel());
                        dictionaryTrained = true;
                        dictBytes = dr.dictBytes();
                        dictSamples = dr.samples();
                        dictNote = "trained " + dictBytes + " B from " + dictSamples + " samples; recompressed "
                                + cr.records() + " record(s) at level " + effective.defaultLevel();
                        if (log != null) {
                            log.accept("dictionary " + dictNote);
                        }
                    } catch (IOException | RuntimeException e) {
                        dictNote = "failed (conversion continues without dictionary): " + e.getMessage();
                        if (log != null) {
                            log.accept("dictionary training " + dictNote);
                        }
                    }
                }
            } else if (!effectiveDict.enabled()) {
                dictNote = "disabled by option";
            }

            StoreStats stats = store.stats();
            store.close();
            store = null;

            Path backupDir = storeDir.resolve("backup").resolve("anvil-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()));
            List<Path[]> moved = new ArrayList<>();
            try {
                for (WorldLayout.Dim dim : WorldLayout.existingDimensions(root)) {
                    for (String kind : WorldLayout.KINDS) {
                        Path dir = WorldLayout.dimDir(root, dim.name()).resolve(kind);
                        if (!Files.isDirectory(dir)) {
                            continue;
                        }
                        String rel = root.relativize(dir).toString().replace('\\', '/');
                        Path target = backupDir.resolve(rel);
                        Files.createDirectories(target.getParent());
                        Files.move(dir, target);
                        moved.add(new Path[]{dir, target});
                    }
                }
            } catch (IOException moveError) {
                for (int i = moved.size() - 1; i >= 0; i--) {
                    Path[] m = moved.get(i);
                    try {
                        if (!Files.exists(m[0])) {
                            Files.move(m[1], m[0]);
                        }
                    } catch (IOException ignored) {
                    }
                }
                throw new IOException("failed to move original region folders into backup: " + moveError
                        + " (store kept at " + storeDir + ")", moveError);
            }
            if (log != null) {
                log.accept("converted records=" + records + " raw=" + raw + " store=" + stats.packFileBytes() + " backup=" + backupDir);
            }
            return new Result(records, raw, stats.packFileBytes(), System.currentTimeMillis() - t0, root, storeDir, backupDir, per,
                    dictionaryTrained, dictBytes, dictSamples, dictNote);
        } catch (IOException | RuntimeException e) {
            if (store != null) {
                try {
                    store.close();
                } catch (IOException ignored) {
                }
            }
            if (created && !Files.exists(storeDir.resolve("backup"))) {
                deleteTree(storeDir);
            }
            throw e;
        }
    }

    private static List<Path> listMca(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.mca")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return files;
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
