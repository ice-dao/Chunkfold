package dev.chunkfold.core;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.Codecs;
import dev.chunkfold.core.store.DictOptions;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreStats;
import dev.chunkfold.core.world.RegionComparer;
import dev.chunkfold.core.world.WorldConverter;
import dev.chunkfold.core.world.WorldExporter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** P3 follow-up: automatic zstd dictionary training on world conversion / bulk import. */
final class DictTests {
    private DictTests() {
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static DictOptions smallOpts() {
        // thresholds sized for a synthetic world (~700 KB of raw NBT) so training triggers fast
        return new DictOptions(true, 8 * 1024, 4L * 1024 * 1024, 500, 64 * 1024);
    }

    static void autoTrainOnConvert() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-dicttest-");
        try {
            Path world = dir.resolve("world");
            writeWorld(world, 120, 6144);
            Path originalRegion = world.resolve("region");
            Path originalCopy = dir.resolve("orig-region");
            copyDir(originalRegion, originalCopy);

            WorldConverter.Result r = WorldConverter.convert(world, StoreConfig.defaults(), smallOpts(), null);
            check(r.dictionaryTrained(), "dictionary must be trained on import, note=" + r.dictionaryNote());
            check(r.dictBytes() > 0 && r.dictBytes() <= 8 * 1024, "dict bytes " + r.dictBytes());
            check(r.dictSamples() == 120, "expected all 120 records sampled, got " + r.dictSamples());
            check(r.records() == 120, "records " + r.records());
            check(Files.isRegularFile(r.storeDir().resolve(ChunkStore.DICT_FILE)), "dict.bin written");
            check(r.storeBytes() > 0, "store bytes");

            try (ChunkStore store = ChunkStore.open(r.storeDir())) {
                check(store.hasDictionary(), "store opens with dictionary");
                StoreStats st = store.stats();
                long[] dictFrames = st.byCodec().get(Codecs.ZSTD_DICT);
                check(dictFrames != null && dictFrames[0] == 120, "all frames recompressed with zstd-dict, got " + dictFrames);
            }

            Path export = dir.resolve("export");
            WorldExporter.export(world, export, null);
            RegionComparer.Result rc = RegionComparer.compare(originalCopy, export.resolve("region"));
            check(rc.ok(), "export vs original must match: " + RegionComparer.describe(rc));
            check(rc.compared() == 120, "compared " + rc.compared());
        } finally {
            deleteQuietly(dir);
        }
    }

    static void skipBelowThreshold() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-dicttest-");
        try {
            Path world = dir.resolve("world");
            writeWorld(world, 20, 2048);
            Path originalCopy = dir.resolve("orig-region");
            copyDir(world.resolve("region"), originalCopy);

            // defaults: minRaw 8 MB, synthetic store is far smaller
            WorldConverter.Result r = WorldConverter.convert(world, null);
            check(!r.dictionaryTrained(), "small store must not train a dictionary");
            check(r.dictionaryNote().startsWith("skipped"), "note: " + r.dictionaryNote());
            check(!Files.exists(r.storeDir().resolve(ChunkStore.DICT_FILE)), "no dict.bin for small store");

            Path export = dir.resolve("export");
            WorldExporter.export(world, export, null);
            RegionComparer.Result rc = RegionComparer.compare(originalCopy, export.resolve("region"));
            check(rc.ok(), "export vs original must match: " + RegionComparer.describe(rc));
        } finally {
            deleteQuietly(dir);
        }
    }

    static void disabledByOption() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-dicttest-");
        try {
            Path world = dir.resolve("world");
            writeWorld(world, 60, 6144);
            WorldConverter.Result r = WorldConverter.convert(world, StoreConfig.defaults(), smallOpts().withEnabled(false), null);
            check(!r.dictionaryTrained(), "disabled must not train");
            check(r.dictionaryNote().contains("disabled"), "note: " + r.dictionaryNote());
            check(!Files.exists(r.storeDir().resolve(ChunkStore.DICT_FILE)), "no dict.bin when disabled");
            try (ChunkStore store = ChunkStore.open(r.storeDir())) {
                check(!store.hasDictionary(), "store has no dictionary");
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    static void trainingFailureIsNonFatal() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-dicttest-");
        try {
            Path world = dir.resolve("world");
            writeWorld(world, 3, 96);
            Path originalCopy = dir.resolve("orig-region");
            copyDir(world.resolve("region"), originalCopy);

            DictOptions opts = new DictOptions(true, 8 * 1024, 64L * 1024, 10, 0);
            WorldConverter.Result r = WorldConverter.convert(world, StoreConfig.defaults(), opts, null);
            check(!r.dictionaryTrained(), "3 tiny records cannot train a dictionary");
            check(r.dictionaryNote().contains("failed"), "note: " + r.dictionaryNote());
            check(r.records() == 3, "records intact: " + r.records());
            check(!Files.exists(r.storeDir().resolve(ChunkStore.DICT_FILE)), "no partial dict.bin");

            Path export = dir.resolve("export");
            WorldExporter.export(world, export, null);
            RegionComparer.Result rc = RegionComparer.compare(originalCopy, export.resolve("region"));
            check(rc.ok(), "export after failed dict training: " + RegionComparer.describe(rc));

            try (ChunkStore store = ChunkStore.open(r.storeDir())) {
                check(!store.hasDictionary(), "store valid without dictionary");
                check(store.size() == 3, "store size " + store.size());
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    private static void writeWorld(Path world, int chunks, int blobBytes) throws IOException {
        Map<Integer, List<RawChunk>> byRegionX = new LinkedHashMap<>();
        for (int i = 0; i < chunks; i++) {
            int gx = i;
            int gz = 0;
            Tag.CompoundTag root = new Tag.CompoundTag();
            root.putInt("DataVersion", 3955);
            root.putInt("xPos", gx);
            root.putInt("zPos", gz);
            root.putString("Status", "minecraft:full");
            root.putInt("marker", i);
            root.put("Blob", new Tag.ByteArrayTag(blob(i, blobBytes)));
            RawChunk rc = new RawChunk(gx & 31, gz & 31, 1000 + i, NbtWriter.writeRoot(root));
            byRegionX.computeIfAbsent(gx >> 5, k -> new ArrayList<>()).add(rc);
        }
        for (Map.Entry<Integer, List<RawChunk>> e : byRegionX.entrySet()) {
            Path dir = world.resolve("region");
            RegionFileWriter.write(dir.resolve("r." + e.getKey() + ".0.mca"), e.getKey(), 0, e.getValue());
        }
    }

    /** Compressible payload: shared periodic pattern plus a small per-chunk variation. */
    private static byte[] blob(int index, int size) {
        byte[] b = new byte[size];
        byte[] pattern = ("chunkfold-dictionary-sample-block-states-biomes-heightmaps-entities-"
                + "block_entities-structures-chunk-section-0001-").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int i = 0; i < size; i++) {
            b[i] = pattern[i % pattern.length];
        }
        b[0] = (byte) index;
        b[1] = (byte) (index >>> 8);
        return b;
    }

    private static void copyDir(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }

    private static void deleteQuietly(Path dir) {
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
