package dev.chunkfold.cli;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.Codecs;
import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.DictOptions;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreStats;
import dev.chunkfold.core.store.StoreVerifier;
import dev.chunkfold.core.world.GenFingerprint;
import dev.chunkfold.core.world.RegionComparer;
import dev.chunkfold.core.world.WorldLayout;
import dev.chunkfold.core.world.WorldConverter;
import dev.chunkfold.core.world.WorldExporter;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** P1 CLI: pack / unpack / verify / stats / doctor / compact / bench. */
final class StoreCli {
    private StoreCli() {
    }

    static void pack(String[] args) throws Exception {
        Path regionDir = null;
        Path storeDir = null;
        String dim = "overworld";
        String kind = "region";
        String codecName = "zstd";
        String only = null;
        String flagsText = "none";
        int level = 3;
        int limit = 0;
        long packSize = 64L * 1024 * 1024;
        DictOptions dictOpts = DictOptions.defaults();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--dim" -> dim = args[++i];
                case "--kind" -> kind = args[++i];
                case "--codec" -> codecName = args[++i];
                case "--level" -> level = Integer.parseInt(args[++i]);
                case "--pack-size" -> packSize = Long.parseLong(args[++i]) * 1024 * 1024;
                case "--only" -> only = args[++i];
                case "--flags" -> flagsText = args[++i];
                case "--limit" -> limit = Integer.parseInt(args[++i]);
                case "--no-dict" -> dictOpts = dictOpts.withEnabled(false);
                case "--dict-size" -> dictOpts = dictOpts.withSize(Integer.parseInt(args[++i]) * 1024);
                case "--dict-budget" -> dictOpts = dictOpts.withSampleBudget(Long.parseLong(args[++i]) * 1024 * 1024);
                case "--dict-samples" -> dictOpts = dictOpts.withMaxSamples(Integer.parseInt(args[++i]));
                case "--dict-min-raw" -> dictOpts = dictOpts.withMinRaw(Long.parseLong(args[++i]) * 1024 * 1024);
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    if (regionDir == null) {
                        regionDir = Path.of(args[i]);
                    } else {
                        storeDir = Path.of(args[i]);
                    }
                }
            }
        }
        if (regionDir == null || storeDir == null) {
            throw new IllegalArgumentException("pack requires <regionDir> <storeDir>");
        }
        if ((ChunkSem.parseFlags(flagsText) & ChunkSem.DIFF_TERRAIN) != 0) {
            throw new IllegalArgumentException("terrain diff can only be enabled in game (/chunkfold diff enable)");
        }
        boolean exists = Files.exists(storeDir.resolve("manifest.cfold"));
        ChunkStore store = exists
                ? ChunkStore.open(storeDir)
                : ChunkStore.create(storeDir, new StoreConfig(packSize, Codecs.parse(codecName), level, Codecs.ZSTD, 19)
                        .withFlags(ChunkSem.parseFlags(flagsText)));
        if (exists) {
            System.out.println("existing store opened; --codec/--level/--pack-size/--flags ignored");
        } else if (ChunkSem.parseFlags(flagsText) != 0) {
            System.out.println("semantic flags: " + ChunkSem.flagsName(store.config().flags()));
        }
        Pattern pattern = only == null ? null : Pattern.compile(only);
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(regionDir, "*.mca")) {
            for (Path p : ds) {
                if (pattern == null || pattern.matcher(p.getFileName().toString()).find()) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));

        long t0 = System.currentTimeMillis();
        long records = 0;
        long raw = 0;
        long errors = 0;
        long remaining = limit <= 0 ? Long.MAX_VALUE : limit;
        outer:
        for (Path file : files) {
            int[] c = RegionFiles.parseCoords(file);
            if (c == null) {
                System.err.println("skip (bad region file name): " + file.getFileName());
                continue;
            }
            RegionFileReader.Result result = RegionFileReader.read(file, c[0], c[1]);
            errors += result.errors().size();
            for (RegionChunk chunk : result.chunks()) {
                if (remaining <= 0) {
                    break outer;
                }
                remaining--;
                int gx = c[0] * 32 + chunk.localX();
                int gz = c[1] * 32 + chunk.localZ();
                store.put(dim + "/" + kind + "/" + gx + "/" + gz, chunk.nbt(), chunk.timestamp());
                records++;
                raw += chunk.nbt().length;
            }
        }
        store.flush();
        if (dictOpts.enabled() && !store.hasDictionary() && store.config().defaultCodec() == Codecs.ZSTD) {
            long liveRaw = store.stats().liveRawBytes();
            if (liveRaw < dictOpts.minRawBytes()) {
                System.out.println("dictionary skipped: live raw " + liveRaw + " B < minRaw " + dictOpts.minRawBytes() + " B");
            } else {
                try {
                    long dt0 = System.currentTimeMillis();
                    ChunkStore.DictResult dr = store.trainDict(dictOpts.sizeBytes(), dictOpts.sampleBudgetBytes(),
                            Math.max(8, dictOpts.maxSamples()));
                    ChunkStore.CompactResult cr = store.compact(level);
                    System.out.printf(Locale.ROOT,
                            "dictionary trained: %d bytes from %d samples (%.2f MB), sha256=%s, recompressed %d records at level %d, took %d ms%n",
                            dr.dictBytes(), dr.samples(), dr.sampleBytes() / 1048576.0, dr.sha256(),
                            cr.records(), level, System.currentTimeMillis() - dt0);
                } catch (IOException | RuntimeException e) {
                    System.out.println("dictionary training failed, store kept without dictionary: " + e.getMessage());
                }
            }
        } else if (store.hasDictionary()) {
            System.out.println("store already has a dictionary (fixed at training time)");
        }
        StoreStats st = store.stats();
        List<String> warnings = store.warnings();
        store.close();
        long ms = System.currentTimeMillis() - t0;
        System.out.printf(Locale.ROOT,
                "packed: records=%d, raw=%.2f MB, storeFiles=%.2f MB, ratio=%.2fx, errors=%d, took=%d ms (%.1f MB/s raw)%n",
                records, raw / 1048576.0, st.packFileBytes() / 1048576.0,
                st.packFileBytes() > 0 ? raw / (double) st.packFileBytes() : 0, errors, ms,
                ms > 0 ? raw / 1048576.0 / (ms / 1000.0) : 0);
        System.out.println("store: " + storeDir.toAbsolutePath());
        for (String w : warnings) {
            System.out.println("  ! " + w);
        }
    }

    static void unpack(String[] args) throws Exception {
        Path storeDir = null;
        Path outDir = null;
        Path verifyAgainst = null;
        String dim = "overworld";
        String kind = "region";
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--dim" -> dim = args[++i];
                case "--kind" -> kind = args[++i];
                case "--verify-against" -> verifyAgainst = Path.of(args[++i]);
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    if (storeDir == null) {
                        storeDir = Path.of(args[i]);
                    } else {
                        outDir = Path.of(args[i]);
                    }
                }
            }
        }
        if (storeDir == null || outDir == null) {
            throw new IllegalArgumentException("unpack requires <storeDir> <outRegionDir>");
        }
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            String prefix = dim + "/" + kind + "/";
            Set<String> regenMissing = new HashSet<>();
            for (String rk : store.regenKeys()) {
                if (rk.startsWith(prefix)) {
                    String suffix = rk.substring(prefix.length());
                    int slash = suffix.indexOf('/');
                    if (slash > 0) {
                        regenMissing.add(suffix.substring(0, slash) + "," + suffix.substring(slash + 1));
                    }
                }
            }
            if (store.regenCount() > 0) {
                System.out.println("note: store has " + store.regenCount() + " regen marker(s) (terrain diff); "
                        + "marked chunks are omitted and regenerated by the game on demand");
            }
            Map<String, List<RawChunk>> regions = new TreeMap<>();
            Map<String, int[]> coordsByRegion = new HashMap<>();
            for (String key : store.keys()) {
                if (!key.startsWith(prefix)) {
                    continue;
                }
                String suffix = key.substring(prefix.length());
                int slash = suffix.lastIndexOf('/');
                if (slash <= 0) {
                    continue;
                }
                int x;
                int z;
                try {
                    x = Integer.parseInt(suffix.substring(0, slash));
                    z = Integer.parseInt(suffix.substring(slash + 1));
                } catch (NumberFormatException e) {
                    continue;
                }
                ChunkStore.Location loc = store.meta(key);
                byte[] raw = store.get(key);
                if (raw == null) {
                    continue;
                }
                int rx = Math.floorDiv(x, 32);
                int rz = Math.floorDiv(z, 32);
                String name = RegionFiles.fileName(rx, rz);
                regions.computeIfAbsent(name, k -> new ArrayList<>())
                        .add(new RawChunk(Math.floorMod(x, 32), Math.floorMod(z, 32), (int) loc.timestamp(), raw));
                coordsByRegion.put(name, new int[]{rx, rz});
            }
            Files.createDirectories(outDir);
            long chunks = 0;
            for (Map.Entry<String, List<RawChunk>> e : regions.entrySet()) {
                int[] rc = coordsByRegion.get(e.getKey());
                RegionFileWriter.write(outDir.resolve(e.getKey()), rc[0], rc[1], e.getValue());
                chunks += e.getValue().size();
            }
            System.out.println("unpacked: regions=" + regions.size() + ", chunks=" + chunks + " -> " + outDir.toAbsolutePath());
            if (verifyAgainst != null) {
                int stripFlags = store.config().flags() & ChunkSem.STRIP_MASK;
                compare(verifyAgainst, outDir, stripFlags, regenMissing);
            }
        }
    }

    private static void compare(Path sourceDir, Path unpackedDir, int stripFlags) throws IOException {
        compare(sourceDir, unpackedDir, stripFlags, Set.of());
    }

    private static void compare(Path sourceDir, Path unpackedDir, int stripFlags, Set<String> allowMissing) throws IOException {
        RegionComparer.Result r = RegionComparer.compare(sourceDir, unpackedDir, stripFlags, allowMissing);
        if (stripFlags != 0) {
            System.out.println("compare ignores stripped fields: " + ChunkSem.flagsName(stripFlags & ChunkSem.STRIP_MASK));
        }
        System.out.println("compare unpacked vs source: " + RegionComparer.describe(r));
        for (String d : r.details()) {
            System.out.println("  ! " + d);
        }
        if (!r.ok()) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    static void compareCmd(String[] args) throws Exception {
        List<String> pos = new ArrayList<>();
        int stripFlags = 0;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--strip")) {
                stripFlags = ChunkSem.parseFlags(args[++i]) & ChunkSem.STRIP_MASK;
            } else if (args[i].startsWith("--")) {
                throw new IllegalArgumentException("unknown option " + args[i]);
            } else {
                pos.add(args[i]);
            }
        }
        if (pos.size() < 2) {
            throw new IllegalArgumentException("compare requires <dirA> <dirB>");
        }
        RegionComparer.Result r = RegionComparer.compare(Path.of(pos.get(0)), Path.of(pos.get(1)), stripFlags);
        System.out.println("compare: " + RegionComparer.describe(r));
        for (String d : r.details()) {
            System.out.println("  ! " + d);
        }
        System.out.println(r.ok() ? "RESULT: PASS" : "RESULT: FAIL");
        if (!r.ok()) {
            System.exit(1);
        }
    }

    static void worldConvert(String[] args) throws Exception {
        Path world = null;
        int flags = 0;
        DictOptions dictOpts = DictOptions.defaults();
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--flags" -> flags = ChunkSem.parseFlags(args[++i]);
                case "--no-dict" -> dictOpts = dictOpts.withEnabled(false);
                case "--dict-size" -> dictOpts = dictOpts.withSize(Integer.parseInt(args[++i]) * 1024);
                case "--dict-budget" -> dictOpts = dictOpts.withSampleBudget(Long.parseLong(args[++i]) * 1024 * 1024);
                case "--dict-samples" -> dictOpts = dictOpts.withMaxSamples(Integer.parseInt(args[++i]));
                case "--dict-min-raw" -> dictOpts = dictOpts.withMinRaw(Long.parseLong(args[++i]) * 1024 * 1024);
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    world = Path.of(args[i]);
                }
            }
        }
        if (world == null) {
            throw new IllegalArgumentException("world-convert requires <worldDir>");
        }
        if ((flags & ChunkSem.DIFF_TERRAIN) != 0) {
            throw new IllegalArgumentException("terrain diff can only be enabled in game (/chunkfold diff enable)");
        }
        WorldConverter.Result r = WorldConverter.convert(world, StoreConfig.defaults().withFlags(flags), dictOpts,
                msg -> System.out.println("[convert] " + msg));
        System.out.printf(Locale.ROOT,
                "world convert: records=%d, raw=%.2f MB, store=%.2f MB, dictionary=%s, took=%d ms%nbackup: %s%nstore:  %s%n",
                r.records(), r.rawBytes() / 1048576.0, r.storeBytes() / 1048576.0,
                r.dictionaryTrained() ? "trained (" + r.dictBytes() + " B, " + r.dictSamples() + " samples)" : r.dictionaryNote(),
                r.elapsedMs(), r.backupDir(), r.storeDir());
        for (Map.Entry<String, long[]> e : r.perDimKind().entrySet()) {
            System.out.printf(Locale.ROOT, "  %-28s records=%-8d raw=%.2f MB%n", e.getKey(), e.getValue()[0], e.getValue()[1] / 1048576.0);
        }
    }

    static void worldExport(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("world-export requires <worldDir> <targetWorldDir>");
        }
        WorldExporter.Result r = WorldExporter.export(Path.of(args[1]), Path.of(args[2]), msg -> System.out.println("[export] " + msg));
        System.out.printf(Locale.ROOT,
                "world export: chunks=%d, regions=%d, copiedFiles=%d, raw=%.2f MB, took=%d ms -> %s%n",
                r.chunks(), r.regions(), r.copiedFiles(), r.rawBytes() / 1048576.0, r.elapsedMs(), r.targetDir());
    }

    static void stats(String[] args) throws Exception {
        Path storeDir = Path.of(args[1]);
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            StoreStats st = store.stats();
            System.out.println("store: " + store.dir());
            System.out.println("live keys: " + st.liveKeys() + ", packs: " + st.packs());
            System.out.printf(Locale.ROOT, "pack files: %.2f MB, live raw: %.2f MB, live payload: %.2f MB, live frames: %.2f MB%n",
                    st.packFileBytes() / 1048576.0, st.liveRawBytes() / 1048576.0,
                    st.livePayloadBytes() / 1048576.0, st.liveStoredBytes() / 1048576.0);
            System.out.printf(Locale.ROOT, "ratio raw/files: %.2fx, raw/payload: %.2fx%n",
                    st.packFileBytes() > 0 ? st.liveRawBytes() / (double) st.packFileBytes() : 0,
                    st.livePayloadBytes() > 0 ? st.liveRawBytes() / (double) st.livePayloadBytes() : 0);
            System.out.println("by codec (live):");
            System.out.println("  codec  count      raw MB   payload MB  frame MB   raw/payload");
            for (Map.Entry<Integer, long[]> e : st.byCodec().entrySet()) {
                long[] a = e.getValue();
                System.out.printf(Locale.ROOT, "  %-6s %-8d %8.2f   %8.2f   %8.2f   %.2fx%n",
                        Codecs.name(e.getKey()), a[0], a[1] / 1048576.0, a[2] / 1048576.0, a[3] / 1048576.0,
                        a[2] > 0 ? a[1] / (double) a[2] : 0);
            }
            long blobCount = 0;
            long blobRaw = 0;
            long blobStored = 0;
            long blobRefs = 0;
            long chunkRaw = 0;
            long chunkStored = 0;
            for (String k : store.keys()) {
                ChunkStore.Location loc = store.meta(k);
                if (k.startsWith(ChunkSem.BLOB_PREFIX)) {
                    blobCount++;
                    blobRaw += loc.rawLen();
                    blobStored += loc.storedLen();
                } else {
                    chunkRaw += loc.rawLen();
                    chunkStored += loc.storedLen();
                    if ((loc.flags() & ChunkStore.FLAG_NORMALIZED) != 0) {
                        blobRefs++;
                    }
                }
            }
            int flags = store.config().flags();
            System.out.println("semantics: flags=" + flags + " (" + ChunkSem.flagsName(flags) + "), dictionary="
                    + (store.hasDictionary() ? "yes" : "no"));
            if ((flags & ChunkSem.DIFF_TERRAIN) != 0 || store.regenCount() > 0) {
                System.out.println("terrain diff: enabled=" + ((flags & ChunkSem.DIFF_TERRAIN) != 0)
                        + ", regen markers=" + store.regenCount() + ", fingerprint="
                        + (store.genFingerprint().isEmpty() ? "(none)" : store.genFingerprint()));
            }
            if (blobCount > 0 || blobRefs > 0) {
                System.out.printf(Locale.ROOT,
                        "  section blobs: %d unique, raw %.2f MB, stored %.2f MB; normalized chunk records: %d; chunk raw %.2f MB, stored %.2f MB%n",
                        blobCount, blobRaw / 1048576.0, blobStored / 1048576.0, blobRefs,
                        chunkRaw / 1048576.0, chunkStored / 1048576.0);
            }
            for (String w : store.warnings()) {
                System.out.println("  ! " + w);
            }
        }
    }

    static void trainDict(String[] args) throws Exception {
        Path storeDir = null;
        int sizeKb = 110;
        long budgetMb = 64;
        int maxSamples = 4000;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--size" -> sizeKb = Integer.parseInt(args[++i]);
                case "--budget" -> budgetMb = Long.parseLong(args[++i]);
                case "--samples" -> maxSamples = Integer.parseInt(args[++i]);
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    storeDir = Path.of(args[i]);
                }
            }
        }
        if (storeDir == null) {
            throw new IllegalArgumentException("train-dict requires <storeDir>");
        }
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            long t0 = System.currentTimeMillis();
            ChunkStore.DictResult r = store.trainDict(sizeKb * 1024, budgetMb * 1024 * 1024, maxSamples);
            System.out.printf(Locale.ROOT,
                    "trained dictionary: %d bytes from %d samples (%.2f MB), sha256=%s, took=%d ms%n",
                    r.dictBytes(), r.samples(), r.sampleBytes() / 1048576.0, r.sha256(), System.currentTimeMillis() - t0);
            System.out.println("run 'compact' to recompress existing records with the dictionary");
        }
    }

    static void diffStatus(String[] args) throws Exception {
        Path world = null;
        String extra = "";
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--extra")) {
                extra = args[++i];
            } else if (args[i].startsWith("--")) {
                throw new IllegalArgumentException("unknown option " + args[i]);
            } else {
                world = Path.of(args[i]);
            }
        }
        if (world == null) {
            throw new IllegalArgumentException("diff-status requires <worldDir>");
        }
        Path storeDir = world.toAbsolutePath().normalize().resolve(WorldLayout.STORE_DIR_NAME);
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            int flags = store.config().flags();
            boolean enabled = (flags & ChunkSem.DIFF_TERRAIN) != 0;
            GenFingerprint.Check c = GenFingerprint.check(store, world, extra);
            System.out.println("terrain diff: enabled=" + enabled + ", flags=" + flags + " (" + ChunkSem.flagsName(flags) + ")");
            System.out.println("regen markers: " + store.regenCount());
            System.out.println("fingerprint stored:  " + (c.stored().isEmpty() ? "(none)" : c.stored()));
            System.out.println("fingerprint current: " + c.current());
            for (Map.Entry<String, String> e : c.detail().parts().entrySet()) {
                System.out.println("  " + e.getKey() + "=" + e.getValue());
            }
            if (!enabled && c.stored().isEmpty()) {
                System.out.println("RESULT: DIFF OFF");
            } else if (c.match()) {
                System.out.println("RESULT: MATCH");
            } else {
                System.out.println("RESULT: MISMATCH - " + store.regenCount()
                        + " chunk(s) are stored as regen markers only; restore the conversion-time version/seed/datapacks (and mods) "
                        + "and run /chunkfold diff seal before upgrading");
                System.exit(1);
            }
        }
    }

    static void verify(String[] args) throws Exception {
        Path storeDir = Path.of(args[1]);
        long t0 = System.currentTimeMillis();
        StoreVerifier.Report r = StoreVerifier.verify(storeDir);
        System.out.printf(Locale.ROOT,
                "verify: packs=%d, putFrames=%d, deleteFrames=%d, badFrames=%d, raw=%.2f MB, payload=%.2f MB, frames=%.2f MB, took=%d ms%n",
                r.packs(), r.putFrames(), r.deleteFrames(), r.badFrames(), r.rawBytes() / 1048576.0,
                r.payloadBytes() / 1048576.0, r.storedBytes() / 1048576.0, System.currentTimeMillis() - t0);
        for (String n : r.notes()) {
            System.out.println("  ! " + n);
        }
        System.out.println(r.ok() ? "RESULT: PASS" : "RESULT: FAIL");
        if (!r.ok()) {
            System.exit(1);
        }
    }

    static void doctor(String[] args) throws Exception {
        Path storeDir = null;
        Path repairDir = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--repair")) {
                repairDir = Path.of(args[++i]);
            } else if (args[i].startsWith("--")) {
                throw new IllegalArgumentException("unknown option " + args[i]);
            } else {
                storeDir = Path.of(args[i]);
            }
        }
        if (storeDir == null) {
            throw new IllegalArgumentException("doctor requires <storeDir>");
        }
        StoreVerifier.Report r = StoreVerifier.verify(storeDir);
        System.out.println("doctor: badFrames=" + r.badFrames() + ", putFrames=" + r.putFrames()
                + ", deleteFrames=" + r.deleteFrames() + ", packs=" + r.packs());
        for (String n : r.notes()) {
            System.out.println("  ! " + n);
        }
        if (repairDir == null) {
            System.out.println(r.ok() ? "store structure OK" : "store has damage; rerun with --repair <newStoreDir> to salvage valid records");
            return;
        }
        if (Files.exists(repairDir.resolve("manifest.cfold"))) {
            throw new IOException("repair target already exists: " + repairDir);
        }
        long t0 = System.currentTimeMillis();
        int copied = 0;
        int failed = 0;
        try (ChunkStore src = ChunkStore.open(storeDir)) {
            StoreConfig cfg = src.config();
            ChunkStore dst = ChunkStore.create(repairDir, cfg);
            for (String key : new TreeSet<>(src.keys())) {
                try {
                    ChunkStore.Location loc = src.meta(key);
                    dst.put(key, src.get(key), loc.timestamp());
                    copied++;
                } catch (Exception e) {
                    failed++;
                    if (failed <= 20) {
                        System.out.println("  ! skip " + key + ": " + e.getMessage());
                    }
                }
            }
            dst.flush();
            StoreStats st = dst.stats();
            dst.close();
            System.out.printf(Locale.ROOT, "repaired: copied=%d, failed=%d, raw=%.2f MB, storeFiles=%.2f MB, took=%d ms -> %s%n",
                    copied, failed, st.liveRawBytes() / 1048576.0, st.packFileBytes() / 1048576.0,
                    System.currentTimeMillis() - t0, repairDir.toAbsolutePath());
        }
    }

    static void compact(String[] args) throws Exception {
        Path storeDir = null;
        int level = -1;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--level")) {
                level = Integer.parseInt(args[++i]);
            } else if (args[i].startsWith("--")) {
                throw new IllegalArgumentException("unknown option " + args[i]);
            } else {
                storeDir = Path.of(args[i]);
            }
        }
        if (storeDir == null) {
            throw new IllegalArgumentException("compact requires <storeDir>");
        }
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            long t0 = System.currentTimeMillis();
            ChunkStore.CompactResult cr = store.compact(level > 0 ? level : store.config().coldLevel());
            StoreStats after = store.stats();
            System.out.printf(Locale.ROOT,
                    "compacted: records=%d, raw=%.2f MB, stored=%.2f MB, files %.2f MB -> %.2f MB, droppedOrphanBlobs=%d, dict=%s, took=%d ms%n",
                    cr.records(), cr.rawBytes() / 1048576.0, cr.storedBytes() / 1048576.0,
                    cr.fileBytesBefore() / 1048576.0, cr.fileBytesAfter() / 1048576.0, cr.droppedOrphanBlobs(),
                    store.hasDictionary() ? "yes" : "no", System.currentTimeMillis() - t0);
            System.out.printf(Locale.ROOT, "after: live keys=%d, packs=%d, pack files=%.2f MB, ratio raw/files=%.2fx%n",
                    after.liveKeys(), after.packs(), after.packFileBytes() / 1048576.0,
                    after.packFileBytes() > 0 ? after.liveRawBytes() / (double) after.packFileBytes() : 0);
        }
    }

    static void bench(String[] args) throws Exception {
        Path regionDir = null;
        int limit = 5000;
        String only = null;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--limit" -> limit = Integer.parseInt(args[++i]);
                case "--only" -> only = args[++i];
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    regionDir = Path.of(args[i]);
                }
            }
        }
        if (regionDir == null) {
            throw new IllegalArgumentException("bench requires <regionDir>");
        }
        Pattern pattern = only == null ? null : Pattern.compile(only);
        List<byte[]> raws = new ArrayList<>();
        long remaining = limit <= 0 ? Long.MAX_VALUE : limit;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(regionDir, "*.mca")) {
            List<Path> files = new ArrayList<>();
            for (Path p : ds) {
                if (pattern == null || pattern.matcher(p.getFileName().toString()).find()) {
                    files.add(p);
                }
            }
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            outer:
            for (Path file : files) {
                int[] c = RegionFiles.parseCoords(file);
                if (c == null) {
                    continue;
                }
                for (RegionChunk chunk : RegionFileReader.read(file, c[0], c[1]).chunks()) {
                    if (remaining-- <= 0) {
                        break outer;
                    }
                    raws.add(chunk.nbt());
                }
            }
        }
        long rawTotal = 0;
        for (byte[] r : raws) {
            rawTotal += r.length;
        }
        System.out.printf(Locale.ROOT, "bench: chunks=%d, raw=%.2f MB (in-memory sample)%n", raws.size(), rawTotal / 1048576.0);
        System.out.println("  codec      stored MB  ratio   enc MB/s  dec MB/s  verify");
        int[][] cfgs = {{Codecs.ZLIB, 6}, {Codecs.ZSTD, 1}, {Codecs.ZSTD, 3}, {Codecs.ZSTD, 9}, {Codecs.ZSTD, 19}};
        for (int[] cfg : cfgs) {
            List<byte[]> stored = new ArrayList<>(raws.size());
            long t0 = System.nanoTime();
            long storedTotal = 0;
            for (byte[] raw : raws) {
                byte[] s = Codecs.compress(cfg[0], raw, cfg[1]);
                stored.add(s);
                storedTotal += s.length;
            }
            long t1 = System.nanoTime();
            int bad = 0;
            for (int i = 0; i < raws.size(); i++) {
                byte[] d = Codecs.decompress(cfg[0], stored.get(i), raws.get(i).length);
                if (!Arrays.equals(d, raws.get(i))) {
                    bad++;
                }
            }
            long t2 = System.nanoTime();
            double encSec = (t1 - t0) / 1e9;
            double decSec = (t2 - t1) / 1e9;
            System.out.printf(Locale.ROOT, "  %-10s %9.2f  %5.2fx  %8.1f  %8.1f  %s%n",
                    Codecs.name(cfg[0]) + "-" + cfg[1], storedTotal / 1048576.0,
                    storedTotal > 0 ? rawTotal / (double) storedTotal : 0,
                    rawTotal / 1048576.0 / Math.max(encSec, 1e-6) / 1.0, rawTotal / 1048576.0 / Math.max(decSec, 1e-6),
                    bad == 0 ? "ok" : ("BAD=" + bad));
        }
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f MB", bytes / 1048576.0);
    }
}
