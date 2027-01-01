package dev.chunkfold.core;

import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.Codecs;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreStats;
import dev.chunkfold.core.store.StoreVerifier;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** P1 store core tests: format, recovery, compaction, concurrency. */
final class StoreTests {
    private StoreTests() {
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void eq(Object expected, Object actual, String msg) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
        }
    }

    static byte[] payload(int seed, int size) {
        byte[] b = new byte[size];
        Random r = new Random(seed);
        for (int i = 0; i < size; i++) {
            b[i] = i < size / 2 ? (byte) ((i % 11) * 7 ^ (seed & 0xFF)) : (byte) r.nextInt(256);
        }
        return b;
    }

    static void codecs() {
        for (int codec : new int[]{Codecs.RAW, Codecs.ZLIB, Codecs.ZSTD}) {
            int[] levels = codec == Codecs.ZSTD ? new int[]{1, 3, 19} : codec == Codecs.ZLIB ? new int[]{6} : new int[]{0};
            for (int level : levels) {
                for (int size : new int[]{0, 1, 100, 10_000, 200_000}) {
                    byte[] raw = payload(size + level * 31 + codec, size);
                    byte[] stored = Codecs.compress(codec, raw, level);
                    byte[] back = Codecs.decompress(codec, stored, raw.length);
                    check(Arrays.equals(raw, back), "codec roundtrip " + codec + "/" + level + " size " + size);
                }
            }
        }
        byte[] raw = payload(1, 5000);
        byte[] stored = Codecs.compress(Codecs.ZSTD, raw, 3);
        stored[stored.length / 2] ^= 0x5A;
        boolean threw = false;
        byte[] out = null;
        try {
            out = Codecs.decompress(Codecs.ZSTD, stored, raw.length);
        } catch (RuntimeException e) {
            threw = true;
        }
        check(threw || !Arrays.equals(raw, out), "corrupt zstd payload must not decode back to the original bytes");
    }

    static void basicPutGetReopen() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-store-");
        try {
            Path s = dir.resolve("s");
            StoreConfig cfg = StoreConfig.defaults().withPackSizeTarget(1 << 20).withDefault(Codecs.ZSTD, 3);
            Map<String, byte[]> expected = new LinkedHashMap<>();
            Map<String, Long> timestamps = new HashMap<>();
            try (ChunkStore store = ChunkStore.create(s, cfg)) {
                for (int i = 0; i < 200; i++) {
                    String key = "overworld/region/" + i + "/" + (i * 3);
                    byte[] val = payload(i, 200 + (i * 37) % 3000);
                    store.put(key, val, 1000L + i);
                    expected.put(key, val);
                    timestamps.put(key, 1000L + i);
                }
                for (int i = 0; i < 50; i++) {
                    String key = "overworld/region/" + (i * 2) + "/" + (i * 6);
                    check(store.delete(key), "delete existing " + key);
                    expected.remove(key);
                }
                check(!store.delete("does/not/exist"), "delete missing key returns false");
                byte[] overwritten = payload(999, 500);
                store.put("overworld/region/0/0", overwritten, 7777L);
                expected.put("overworld/region/0/0", overwritten);
                timestamps.put("overworld/region/0/0", 7777L);
                store.flush();
                eq(expected.size(), store.size(), "live size");
            }
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(expected.size(), store.size(), "size after reopen");
                for (Map.Entry<String, byte[]> e : expected.entrySet()) {
                    check(Arrays.equals(e.getValue(), store.get(e.getKey())), "value mismatch for " + e.getKey());
                }
                eq(7777L, store.meta("overworld/region/0/0").timestamp(), "timestamp");
                check(store.get("overworld/region/2/6") == null, "deleted key must be absent");
                check(store.warnings().isEmpty(), "unexpected warnings: " + store.warnings());
            }
            StoreVerifier.Report rep = StoreVerifier.verify(s);
            check(rep.ok(), "verify ok: " + rep.notes());
        } finally {
            deleteQuietly(dir);
        }
    }

    static void rotationAndOverwrite() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-rot-");
        try {
            Path s = dir.resolve("s");
            Map<String, byte[]> expected = new HashMap<>();
            StoreConfig cfg = StoreConfig.defaults().withPackSizeTarget(64 * 1024);
            try (ChunkStore store = ChunkStore.create(s, cfg)) {
                Random rnd = new Random(5);
                for (int i = 0; i < 400; i++) {
                    String key = "k" + rnd.nextInt(150);
                    byte[] val = payload(i, 2000 + rnd.nextInt(3000));
                    store.put(key, val, i);
                    expected.put(key, val);
                }
                store.flush();
            }
            long packCount;
            try (Stream<Path> list = Files.list(s)) {
                packCount = list.filter(p -> p.getFileName().toString().startsWith("data-")).count();
            }
            check(packCount >= 4, "expected multiple packs, got " + packCount);
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(expected.size(), store.size(), "live size after rotation");
                for (Map.Entry<String, byte[]> e : expected.entrySet()) {
                    check(Arrays.equals(e.getValue(), store.get(e.getKey())), "value after rotation " + e.getKey());
                }
                check(store.warnings().isEmpty(), "warnings: " + store.warnings());
            }
            check(StoreVerifier.verify(s).ok(), "verify after rotation");
        } finally {
            deleteQuietly(dir);
        }
    }

    static void tornTailGarbage() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-torn-");
        try {
            Path s = dir.resolve("s");
            try (ChunkStore store = ChunkStore.create(s, StoreConfig.defaults())) {
                for (int i = 0; i < 20; i++) {
                    store.put("k" + i, payload(i, 500), i);
                }
                store.flush();
            }
            Path pack = packFiles(s).get(0);
            byte[] garbage = new byte[200];
            new Random(3).nextBytes(garbage);
            Files.write(pack, garbage, StandardOpenOption.APPEND);

            try (ChunkStore store = ChunkStore.open(s)) {
                eq(20, store.size(), "size after garbage tail");
                check(store.warnings().stream().anyMatch(w -> w.contains("dropped")), "expected dropped-tail warning: " + store.warnings());
                store.put("extra/key", payload(77, 333), 1L);
                store.flush();
            }
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(21, store.size(), "size after append");
                check(store.get("extra/key") != null, "appended record readable");
                check(store.warnings().isEmpty(), "reopen after repair should be clean: " + store.warnings());
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    static void crashTailRecovery() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-crash-");
        try {
            Path s1 = dir.resolve("s1");
            try (ChunkStore store = ChunkStore.create(s1, StoreConfig.defaults())) {
                for (int i = 0; i < 20; i++) {
                    store.put("k" + i, payload(i, 400), i);
                }
                store.flush();
            }
            // s2: five more records written but never flushed
            Path s2 = dir.resolve("s2");
            copyDir(s1, s2);
            try (ChunkStore store = ChunkStore.open(s2)) {
                for (int i = 20; i < 25; i++) {
                    store.put("k" + i, payload(i, 400), i);
                }
                copyDir(s2, dir.resolve("s3"));
                copyDir(s2, dir.resolve("s4"));
            }
            // s3: crash snapshot with the last frame cut in half
            Path s3 = dir.resolve("s3");
            Path pack = packFiles(s3).get(0);
            byte[] bytes = Files.readAllBytes(pack);
            Files.write(pack, Arrays.copyOf(bytes, bytes.length - 25));
            try (ChunkStore store = ChunkStore.open(s3)) {
                eq(24, store.size(), "torn last frame dropped, earlier unflushed frames kept");
                check(store.warnings().stream().anyMatch(w -> w.contains("dropped")), "expected drop warning: " + store.warnings());
                for (int i = 0; i < 24; i++) {
                    check(Arrays.equals(payload(i, 400), store.get("k" + i)), "value k" + i);
                }
                store.put("k99", payload(99, 400), 99);
                store.flush();
            }
            try (ChunkStore store = ChunkStore.open(s3)) {
                eq(25, store.size(), "store usable after recovery");
            }
            // s4: intact snapshot, all complete unflushed frames verified by CRC and kept
            try (ChunkStore store = ChunkStore.open(dir.resolve("s4"))) {
                eq(25, store.size(), "complete unflushed frames recovered via CRC verified tail");
                for (int i = 0; i < 25; i++) {
                    check(Arrays.equals(payload(i, 400), store.get("k" + i)), "value s4 k" + i);
                }
            }
            check(StoreVerifier.verify(s3).ok(), "verify s3 after recovery");
            check(StoreVerifier.verify(dir.resolve("s4")).ok(), "verify s4");
        } finally {
            deleteQuietly(dir);
        }
    }

    static void corruptTailFrameDropped() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-corrupt-");
        try {
            Path s = dir.resolve("s");
            try (ChunkStore store = ChunkStore.create(s, StoreConfig.defaults())) {
                for (int i = 0; i < 10; i++) {
                    store.put("k" + i, payload(i, 600), i);
                }
                store.flush();
            }
            // append a syntactically valid frame whose payload byte is flipped
            byte[] good = Files.readAllBytes(packFiles(s).get(0));
            // rebuild a standalone valid frame by writing one record to another store and taking its bytes
            Path t = dir.resolve("t");
            try (ChunkStore other = ChunkStore.create(t, StoreConfig.defaults())) {
                other.put("k10", payload(10, 600), 10);
                other.flush();
            }
            byte[] frame = Files.readAllBytes(packFiles(t).get(0)); // 8192-byte region-free pack: actually pack has only frames
            frame[frame.length - 5] ^= 0x7F;
            check(Arrays.equals(payload(9, 600), ChunkStoreHarness.get(s, "k9")), "precondition: original store intact");
            Files.write(packFiles(s).get(0), frame, StandardOpenOption.APPEND);
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(10, store.size(), "corrupted tail frame must be dropped");
                check(store.get("k10") == null, "corrupted frame not indexed");
                check(store.warnings().stream().anyMatch(w -> w.contains("dropped")), "expected drop warning: " + store.warnings());
            }
            check(good.length > 0, "sanity");
        } finally {
            deleteQuietly(dir);
        }
    }

    static void manifestSlotFallback() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-manifest-");
        try {
            Path base = dir.resolve("base");
            try (ChunkStore store = ChunkStore.create(base, StoreConfig.defaults())) {
                for (int i = 0; i < 10; i++) {
                    store.put("k" + i, payload(i, 400), i);
                }
                store.flush();
            }
            for (int slot = 0; slot < 2; slot++) {
                Path s = dir.resolve("slot" + slot);
                copyDir(base, s);
                byte[] mf = Files.readAllBytes(s.resolve("manifest.cfold"));
                // find the newest valid slot and corrupt its payload
                long bestSeq = -1;
                int bestSlot = -1;
                for (int sl = 0; sl < 2; sl++) {
                    int off = sl * 4096;
                    long seq = ((long) (mf[off + 8] & 0xFF) << 56) | ((long) (mf[off + 9] & 0xFF) << 48) | ((long) (mf[off + 10] & 0xFF) << 40)
                            | ((long) (mf[off + 11] & 0xFF) << 32) | ((long) (mf[off + 12] & 0xFF) << 24) | ((long) (mf[off + 13] & 0xFF) << 16)
                            | ((long) (mf[off + 14] & 0xFF) << 8) | (mf[off + 15] & 0xFF);
                    if (seq > bestSeq && (mf[off] & 0xFF) == 0x43 && mf[off + 1] == 'F') {
                        bestSeq = seq;
                        bestSlot = sl;
                    }
                }
                check(bestSlot >= 0, "manifest slot found");
                mf[bestSlot * 4096 + 28 + 4] ^= 0x55;
                Files.write(s.resolve("manifest.cfold"), mf);
                try (ChunkStore store = ChunkStore.open(s)) {
                    eq(10, store.size(), "all records survive manifest slot corruption (slot " + bestSlot + ")");
                    for (int i = 0; i < 10; i++) {
                        check(Arrays.equals(payload(i, 400), store.get("k" + i)), "value k" + i);
                    }
                }
                check(StoreVerifier.verify(s).ok(), "verify ok after manifest fallback");
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    static void manifestMissingRebuild() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-rebuild-");
        try {
            Path s = dir.resolve("s");
            try (ChunkStore store = ChunkStore.create(s, StoreConfig.defaults().withPackSizeTarget(32 * 1024))) {
                for (int i = 0; i < 60; i++) {
                    store.put("k" + i, payload(i, 1500), i);
                }
                store.flush();
            }
            int packCount = packFiles(s).size();
            check(packCount >= 2, "expected multiple packs, got " + packCount);
            Files.delete(s.resolve("manifest.cfold"));
            try (ChunkStore store = ChunkStore.open(s)) {
                check(store.rebuiltManifest(), "rebuilt flag must be set");
                eq(60, store.size(), "all records recovered without manifest");
                check(store.warnings().stream().anyMatch(w -> w.contains("rebuilt")), "expected rebuilt warning: " + store.warnings());
                for (int i = 0; i < 60; i++) {
                    check(Arrays.equals(payload(i, 1500), store.get("k" + i)), "value k" + i);
                }
            }
            try (ChunkStore store = ChunkStore.open(s)) {
                check(!store.rebuiltManifest(), "second open uses the rewritten manifest");
                check(store.warnings().isEmpty(), "second open warnings: " + store.warnings());
                eq(60, store.size(), "size after second open");
            }
            check(StoreVerifier.verify(s).ok(), "verify after rebuild");
        } finally {
            deleteQuietly(dir);
        }
    }

    static void orphanPackCleanup() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-orphan-");
        try {
            Path s = dir.resolve("s");
            try (ChunkStore store = ChunkStore.create(s, StoreConfig.defaults())) {
                for (int i = 0; i < 5; i++) {
                    store.put("k" + i, payload(i, 300), i);
                }
                store.flush();
            }
            Path orphan = s.resolve("data-999999.pack");
            Files.write(orphan, new byte[]{1, 2, 3, 4, 5});
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(5, store.size(), "records intact");
                check(store.warnings().stream().anyMatch(w -> w.contains("orphan")), "expected orphan warning: " + store.warnings());
                check(!Files.exists(orphan), "orphan pack must be deleted");
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    static void compaction() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-compact-");
        try {
            Path s = dir.resolve("s");
            Map<String, byte[]> expected = new HashMap<>();
            StoreConfig cfg = StoreConfig.defaults().withPackSizeTarget(64 * 1024);
            try (ChunkStore store = ChunkStore.create(s, cfg)) {
                for (int i = 0; i < 200; i++) {
                    String key = "k" + i;
                    byte[] val = payload(i, 1500 + (i % 5) * 400);
                    store.put(key, val, i);
                    expected.put(key, val);
                }
                for (int i = 0; i < 60; i++) {
                    String key = "k" + (i * 3);
                    byte[] val = payload(1000 + i, 2000);
                    store.put(key, val, 5000 + i);
                    expected.put(key, val);
                }
                for (int i = 0; i < 40; i++) {
                    String key = "k" + (i * 5 + 1);
                    store.delete(key);
                    expected.remove(key);
                }
                store.flush();
            }
            StoreStats before;
            try (ChunkStore store = ChunkStore.open(s)) {
                before = store.stats();
                check(before.packs() >= 3, "expected several packs before compaction, got " + before.packs());
                ChunkStore.CompactResult cr = store.compact(9);
                eq(expected.size(), cr.records(), "compacted record count");
                check(cr.fileBytesAfter() < cr.fileBytesBefore(), "compaction should shrink: " + cr.fileBytesBefore() + " -> " + cr.fileBytesAfter());
                StoreStats after = store.stats();
                eq(expected.size(), after.liveKeys(), "live keys after compaction");
                eq(1, after.packs(), "one pack after compaction");
            }
            eq(1, packFiles(s).size(), "exactly one pack file after compaction and close");
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(expected.size(), store.size(), "size after reopen");
                for (Map.Entry<String, byte[]> e : expected.entrySet()) {
                    check(Arrays.equals(e.getValue(), store.get(e.getKey())), "value after compaction " + e.getKey());
                }
                for (int i = 0; i < 40; i++) {
                    check(store.get("k" + (i * 5 + 1)) == null, "deleted key absent after compaction");
                }
                check(store.warnings().isEmpty(), "warnings after compaction: " + store.warnings());
                // new writes after compaction land in the new active pack
                store.put("post/compact", payload(4242, 900), 4242);
                store.flush();
            }
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(expected.size() + 1, store.size(), "post compaction write persisted");
                check(Arrays.equals(payload(4242, 900), store.get("post/compact")), "post compaction value");
            }
            check(StoreVerifier.verify(s).ok(), "verify after compaction");
        } finally {
            deleteQuietly(dir);
        }
    }

    static void concurrentReaders() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-concurrent-");
        try {
            Path s = dir.resolve("s");
            byte[] fixed = payload(7, 256);
            ExecutorService pool = Executors.newFixedThreadPool(5);
            try (ChunkStore store = ChunkStore.create(s, StoreConfig.defaults().withPackSizeTarget(64 * 1024))) {
                for (int i = 0; i < 300; i++) {
                    store.put("c/" + i, fixed, i);
                }
                store.flush();
                AtomicBoolean stop = new AtomicBoolean();
                AtomicInteger errors = new AtomicInteger();
                List<Future<?>> futures = new ArrayList<>();
                for (int r = 0; r < 4; r++) {
                    futures.add(pool.submit(() -> {
                        Random rnd = new Random(Thread.currentThread().getId());
                        while (!stop.get()) {
                            try {
                                String key = "c/" + rnd.nextInt(300);
                                byte[] v = store.get(key);
                                if (v != null && !Arrays.equals(fixed, v)) {
                                    errors.incrementAndGet();
                                }
                            } catch (Exception e) {
                                errors.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }
                for (int i = 300; i < 500; i++) {
                    store.put("c/" + i, fixed, i);
                }
                for (int i = 0; i < 50; i++) {
                    store.delete("c/" + i);
                }
                for (int i = 50; i < 100; i++) {
                    store.put("c/" + i, fixed, 9000 + i);
                }
                store.flush();
                stop.set(true);
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                eq(0, errors.get(), "reader errors");
                eq(450, store.size(), "final size");
            } finally {
                pool.shutdownNow();
            }
            try (ChunkStore store = ChunkStore.open(s)) {
                eq(450, store.size(), "final size after reopen");
                for (int i = 0; i < 50; i++) {
                    check(store.get("c/" + i) == null, "deleted c/" + i);
                }
                for (int i = 50; i < 500; i++) {
                    byte[] v = store.get("c/" + i);
                    check(v != null && Arrays.equals(fixed, v), "value c/" + i);
                }
            }
            check(StoreVerifier.verify(s).ok(), "verify after concurrent run");
        } finally {
            deleteQuietly(dir);
        }
    }

    /** Small helper kept here so tests can peek at a store without leaving it open. */
    private static final class ChunkStoreHarness {
        static byte[] get(Path dir, String key) throws Exception {
            try (ChunkStore store = ChunkStore.open(dir)) {
                return store.get(key);
            }
        }
    }

    private static List<Path> packFiles(Path storeDir) throws IOException {
        List<Path> list = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(storeDir, "data-*.pack")) {
            for (Path p : ds) {
                list.add(p);
            }
        }
        list.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return list;
    }

    private static void copyDir(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            walk.forEach(p -> {
                try {
                    Path target = to.resolve(from.relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else if (!Files.exists(target)) {
                        Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }
}
