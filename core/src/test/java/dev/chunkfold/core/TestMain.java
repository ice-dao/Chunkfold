package dev.chunkfold.core;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.rt.RoundTrip;
import dev.chunkfold.core.scan.ReportWriter;
import dev.chunkfold.core.scan.WorldScanner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

/** Dependency-free test runner for P0 (no JUnit on the classpath). */
public final class TestMain {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        run("nbt_all_types_roundtrip", TestMain::testNbtAllTypes);
        run("nbt_modified_utf8_strings", TestMain::testStrings);
        run("nbt_canonical_hash_order", TestMain::testHashOrder);
        run("region_writer_reader_roundtrip", TestMain::testRegionRoundtrip);
        run("region_external_mcc", TestMain::testExternal);
        run("scanner_smoke", TestMain::testScanner);
        run("roundtrip_harness_smoke", TestMain::testRoundTripHarness);
        run("store_codecs", StoreTests::codecs);
        run("store_basic_put_get_reopen", StoreTests::basicPutGetReopen);
        run("store_rotation_overwrite", StoreTests::rotationAndOverwrite);
        run("store_torn_tail_garbage", StoreTests::tornTailGarbage);
        run("store_crash_tail_recovery", StoreTests::crashTailRecovery);
        run("store_corrupt_tail_frame_dropped", StoreTests::corruptTailFrameDropped);
        run("store_manifest_slot_fallback", StoreTests::manifestSlotFallback);
        run("store_manifest_missing_rebuild", StoreTests::manifestMissingRebuild);
        run("store_orphan_pack_cleanup", StoreTests::orphanPackCleanup);
        run("store_compaction", StoreTests::compaction);
        run("store_concurrent_readers", StoreTests::concurrentReaders);
        run("world_convert_export_roundtrip", WorldTests::convertExportRoundtrip);
        run("sem_dedup_lossless", SemTests::dedupLossless);
        run("sem_strip_light_heightmaps", SemTests::stripLightAndHeightmaps);
        run("sem_dictionary_compact_gc", SemTests::dictionaryCompactAndGc);
        run("sem_missing_blob_fails", SemTests::missingBlobFailsLoudly);
        run("sem_flags_parsing", SemTests::flagsParsing);
        run("diff_content_hashing", DiffTests::contentHashing);
        run("diff_regen_markers", DiffTests::regenMarkers);
        run("diff_fingerprint_sensitivity", DiffTests::fingerprintSensitivity);
        run("diff_zero_loss_drill", DiffTests::zeroLossDrill);
        run("dict_auto_train_on_convert", DictTests::autoTrainOnConvert);
        run("dict_skip_below_threshold", DictTests::skipBelowThreshold);
        run("dict_disabled_by_option", DictTests::disabledByOption);
        run("dict_training_failure_nonfatal", DictTests::trainingFailureIsNonFatal);
        System.out.println("tests: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private interface Check {
        void run() throws Exception;
    }

    private static void run(String name, Check check) {
        try {
            check.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL " + name + ": " + t);
            t.printStackTrace(System.out);
        }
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

    private static void testNbtAllTypes() {
        Tag.CompoundTag root = new Tag.CompoundTag();
        root.putByte("b", -5);
        root.putShort("s", -1234);
        root.putInt("i", 123456789);
        root.putLong("l", Long.MIN_VALUE + 7);
        root.putFloat("f", 1.5f);
        root.putDouble("d", -2.25);
        root.put("ba", new Tag.ByteArrayTag(new byte[]{1, 2, 3, -1, 0}));
        root.putString("ascii", "hello world");
        root.put("ia", new Tag.IntArrayTag(new int[]{1, -2, 3, Integer.MIN_VALUE}));
        root.put("la", new Tag.LongArrayTag(new long[]{Long.MAX_VALUE, -1L, 0L}));

        Tag.ListTag strings = new Tag.ListTag(Tag.STRING);
        strings.add(new Tag.StringTag("a")).add(new Tag.StringTag("中文"));
        root.put("string_list", strings);

        Tag.ListTag compounds = new Tag.ListTag(Tag.COMPOUND);
        Tag.CompoundTag first = new Tag.CompoundTag();
        first.putInt("x", 1);
        first.putString("name", "first");
        Tag.CompoundTag nested = new Tag.CompoundTag();
        nested.putBoolean("flag", true);
        nested.putFloat("ratio", 0.25f);
        first.put("nested", nested);
        compounds.add(first);
        compounds.add(new Tag.CompoundTag().putString("name", "second"));
        root.put("compound_list", compounds);

        root.put("empty_list", new Tag.ListTag(Tag.END));
        root.put("empty_compound", new Tag.CompoundTag());

        byte[] encoded = NbtWriter.writeRoot(root);
        Tag.CompoundTag decoded = NbtReader.readRoot(encoded);

        eq(NbtHash.semanticHash(root), NbtHash.semanticHash(decoded), "semantic hash after roundtrip");
        eq((byte) -5, ((Tag.ByteTag) decoded.get("b")).value(), "byte");
        eq((short) -1234, ((Tag.ShortTag) decoded.get("s")).value(), "short");
        eq(123456789, ((Tag.IntTag) decoded.get("i")).value(), "int");
        eq(Long.MIN_VALUE + 7, ((Tag.LongTag) decoded.get("l")).value(), "long");
        eq(1.5f, ((Tag.FloatTag) decoded.get("f")).value(), "float");
        eq(-2.25, ((Tag.DoubleTag) decoded.get("d")).value(), "double");
        eq(5, ((Tag.ByteArrayTag) decoded.get("ba")).value().length, "byte array length");
        eq("hello world", ((Tag.StringTag) decoded.get("ascii")).value(), "string");
        eq(4, ((Tag.IntArrayTag) decoded.get("ia")).value().length, "int array length");
        eq(3, ((Tag.LongArrayTag) decoded.get("la")).value().length, "long array length");
        eq(2, decoded.getList("string_list").size(), "string list size");
        eq("中文", ((Tag.StringTag) decoded.getList("string_list").get(1)).value(), "string list value");
        Tag.CompoundTag firstOut = (Tag.CompoundTag) decoded.getList("compound_list").get(0);
        eq(1, firstOut.getInt("x", 0), "nested compound int");
        check(firstOut.getCompound("nested").getByte("flag", (byte) 0) == 1, "nested boolean");
        eq(0, decoded.getList("empty_list").size(), "empty list size");
        eq(0, decoded.getCompound("empty_compound").size(), "empty compound size");

        // exact re-encode stability
        byte[] again = NbtWriter.writeRoot(decoded);
        check(java.util.Arrays.equals(encoded, again), "write(read(write(root))) must be byte-identical");
    }

    private static void testStrings() {
        String[] samples = {
                "", "plain ascii", "中文测试", "emoji 😀🎉", "null\u0000inside", "\u0001\u007f\u0080\u07ff\u0800\uffff",
                "surrogate pair \uD83D\uDE00 end"
        };
        for (String s : samples) {
            Tag.CompoundTag root = new Tag.CompoundTag().putString("v", s);
            Tag.CompoundTag back = NbtReader.readRoot(NbtWriter.writeRoot(root));
            eq(s, back.getString("v", null), "modified utf8 roundtrip");
        }
    }

    private static void testHashOrder() {
        Tag.CompoundTag a = new Tag.CompoundTag();
        a.putInt("alpha", 1);
        a.putString("beta", "two");
        a.put("gamma", new Tag.CompoundTag().putLong("inner", 3L));
        Tag.CompoundTag b = new Tag.CompoundTag();
        b.put("gamma", new Tag.CompoundTag().putLong("inner", 3L));
        b.putString("beta", "two");
        b.putInt("alpha", 1);
        eq(NbtHash.semanticHash(a), NbtHash.semanticHash(b), "hash ignores compound key insertion order");

        Tag.CompoundTag c = new Tag.CompoundTag();
        c.putLong("alpha", 1L);
        c.putString("beta", "two");
        c.put("gamma", new Tag.CompoundTag().putLong("inner", 3L));
        check(!NbtHash.semanticHash(a).equals(NbtHash.semanticHash(c)), "tag type matters for semantic hash");

        Tag.ListTag l1 = new Tag.ListTag(Tag.INT).add(new Tag.IntTag(1)).add(new Tag.IntTag(2));
        Tag.ListTag l2 = new Tag.ListTag(Tag.INT).add(new Tag.IntTag(2)).add(new Tag.IntTag(1));
        check(!NbtHash.semanticHash(new Tag.CompoundTag().put("l", l1))
                .equals(NbtHash.semanticHash(new Tag.CompoundTag().put("l", l2))), "list order matters");
    }

    private static void testRegionRoundtrip() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-region-");
        try {
            Path file = dir.resolve("r.2.-3.mca");
            Random rnd = new Random(1234);
            List<RawChunk> chunks = new ArrayList<>();
            Map<Long, String> hashes = new HashMap<>();
            Set<Long> used = new HashSet<>();
            for (int i = 0; i < 40; i++) {
                int lx;
                int lz;
                do {
                    lx = rnd.nextInt(32);
                    lz = rnd.nextInt(32);
                } while (!used.add(((long) lz << 32) | lx));
                Tag.CompoundTag root = buildChunk(rnd, 2 * 32 + lx, -3 * 32 + lz, i);
                byte[] nbt = NbtWriter.writeRoot(root);
                chunks.add(new RawChunk(lx, lz, 1_700_000_000 + i, nbt));
                hashes.put(((long) lz << 32) | lx, NbtHash.semanticHash(root));
            }
            RegionFileWriter.Stats stats = RegionFileWriter.write(file, 2, -3, chunks);
            eq(40, stats.chunks(), "written chunks");
            eq(0, stats.externalChunks(), "external chunks");
            check(Files.size(file) % 4096 == 0, "region file size must be a multiple of 4096, got " + Files.size(file));

            RegionFileReader.Result result = RegionFileReader.read(file, 2, -3);
            check(result.errors().isEmpty(), "read errors: " + result.errors());
            eq(40, result.chunks().size(), "read chunks");
            eq(40, result.compressionHistogram()[2], "all chunks zlib");
            for (RegionChunk c : result.chunks()) {
                String hash = NbtHash.semanticHash(NbtReader.readRoot(c.nbt()));
                long key = ((long) c.localZ() << 32) | c.localX();
                eq(hashes.get(key), hash, "chunk hash at " + c.localX() + "," + c.localZ());
                check(c.timestamp() >= 1_700_000_000, "timestamp preserved");
            }
        } finally {
            deleteQuietly(dir);
        }
    }

    private static void testExternal() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-external-");
        try {
            Random rnd = new Random(99);
            byte[] noise = new byte[1_200_000];
            rnd.nextBytes(noise);
            Tag.CompoundTag root = new Tag.CompoundTag();
            root.putString("id", "chunkfold:test");
            root.put("blob", new Tag.ByteArrayTag(noise));
            Path file = dir.resolve("r.0.0.mca");
            RegionFileWriter.Stats stats = RegionFileWriter.write(file, 0, 0, List.of(new RawChunk(31, 31, 5, NbtWriter.writeRoot(root))));
            eq(1, stats.externalChunks(), "external chunk count");
            check(Files.isRegularFile(dir.resolve("c.31.31.mcc")), "external mcc file must exist");

            RegionFileReader.Result result = RegionFileReader.read(file, 0, 0);
            check(result.errors().isEmpty(), "external read errors: " + result.errors());
            eq(1, result.chunks().size(), "external chunk read back");
            eq(NbtHash.semanticHash(root), NbtHash.semanticHash(NbtReader.readRoot(result.chunks().get(0).nbt())), "external chunk hash");
        } finally {
            deleteQuietly(dir);
        }
    }

    private static void testScanner() throws Exception {
        Path world = Files.createTempDirectory("chunkfold-world-");
        try {
            writeSyntheticWorld(world, 4);
            WorldScanner.Stats st = WorldScanner.scan(world, WorldScanner.Options.defaults());
            eq(4L, st.chunks, "scanned chunks");
            eq(0L, st.errors, "scan errors");
            check(st.rawBytes > 0, "raw bytes");
            long[] data = st.fields.get("sections[].block_states.data");
            check(data != null && data[0] > 0 && data[2] == 4, "sections[].block_states.data field present");
            check(st.fields.containsKey("sections[].BlockLight"), "sections[].BlockLight present");
            check(st.fields.containsKey("sections[].SkyLight"), "sections[].SkyLight present");
            eq(4L, st.blockEntityIds.get("minecraft:chest"), "block entity id histogram");
            eq(4L, st.entityIds.get("minecraft:item_frame"), "entity id histogram");
            eq(4L, st.chunksWithLight, "chunks with light");
            eq(100L, st.topLevelSizes.get("voxy"), "other world entry size");

            String md = ReportWriter.toMarkdown(st, System.currentTimeMillis());
            check(md.contains("sections[].block_states.data"), "markdown contains nested section field");
            check(md.contains("voxy"), "markdown lists other entries");
            String json = ReportWriter.toJson(st);
            check(json.contains("\"chunks\": 4"), "json contains chunk count");
            check(json.contains("sections[].block_states.data"), "json contains field path");

            WorldScanner.Stats limited = WorldScanner.scan(world, new WorldScanner.Options(2, null));
            eq(2L, limited.chunks, "limit respected");
        } finally {
            deleteQuietly(world);
        }
    }

    private static void testRoundTripHarness() throws Exception {
        Path world = Files.createTempDirectory("chunkfold-rt-world-");
        Path out = Files.createTempDirectory("chunkfold-rt-out-");
        try {
            writeSyntheticWorld(world, 6);
            RoundTrip.Result r = RoundTrip.run(world.resolve("region"), out, 0, null);
            check(r.ok(), "roundtrip must pass: " + r);
            eq(6L, r.chunks(), "roundtrip chunk count");
            eq(1L, r.files(), "roundtrip file count");
        } finally {
            deleteQuietly(world);
            deleteQuietly(out);
        }
    }

    private static void writeSyntheticWorld(Path world, int chunkCount) throws Exception {
        Random rnd = new Random(7);
        List<RawChunk> chunks = new ArrayList<>();
        for (int i = 0; i < chunkCount; i++) {
            int lx = i % 8;
            int lz = i / 8;
            Tag.CompoundTag root = buildChunk(rnd, lx, lz, i);
            chunks.add(new RawChunk(lx, lz, 1000 + i, NbtWriter.writeRoot(root)));
        }
        RegionFileWriter.write(world.resolve("region").resolve("r.0.0.mca"), 0, 0, chunks);
        Path voxy = world.resolve("voxy");
        Files.createDirectories(voxy);
        Files.write(voxy.resolve("x.bin"), new byte[100]);
    }

    private static Tag.CompoundTag buildChunk(Random rnd, int chunkX, int chunkZ, int seed) {
        Tag.CompoundTag root = new Tag.CompoundTag();
        root.putInt("DataVersion", 3955);
        root.putInt("xPos", chunkX);
        root.putInt("zPos", chunkZ);
        root.putString("Status", "minecraft:full");

        Tag.ListTag sections = new Tag.ListTag(Tag.COMPOUND);
        for (int s = 0; s < 6; s++) {
            Tag.CompoundTag sec = new Tag.CompoundTag();
            sec.putByte("Y", (byte) s);
            Tag.CompoundTag blockStates = new Tag.CompoundTag();
            Tag.ListTag palette = new Tag.ListTag(Tag.COMPOUND);
            palette.add(new Tag.CompoundTag().putString("Name", "minecraft:stone"));
            palette.add(new Tag.CompoundTag().putString("Name", "minecraft:dirt"));
            blockStates.put("palette", palette);
            long[] data = new long[64];
            for (int i = 0; i < data.length; i++) {
                data[i] = rnd.nextLong();
            }
            blockStates.put("data", new Tag.LongArrayTag(data));
            sec.put("block_states", blockStates);
            sec.put("biomes", new Tag.CompoundTag().put("palette", new Tag.ListTag(Tag.STRING).add(new Tag.StringTag("minecraft:plains"))).put("data", new Tag.LongArrayTag(new long[]{0L})));
            sec.put("BlockLight", new Tag.ByteArrayTag(new byte[2048]));
            sec.put("SkyLight", new Tag.ByteArrayTag(new byte[2048]));
            sections.add(sec);
        }
        root.put("sections", sections);

        Tag.ListTag blockEntities = new Tag.ListTag(Tag.COMPOUND);
        blockEntities.add(new Tag.CompoundTag()
                .putString("id", "minecraft:chest")
                .putInt("x", chunkX * 16 + 1)
                .putInt("y", 64)
                .putInt("z", chunkZ * 16 + 2)
                .putString("CustomName", "chest-" + seed));
        root.put("block_entities", blockEntities);

        Tag.ListTag entities = new Tag.ListTag(Tag.COMPOUND);
        entities.add(new Tag.CompoundTag()
                .putString("id", "minecraft:item_frame")
                .put("Pos", new Tag.ListTag(Tag.DOUBLE)
                        .add(new Tag.DoubleTag(chunkX * 16 + 0.5))
                        .add(new Tag.DoubleTag(65.0))
                        .add(new Tag.DoubleTag(chunkZ * 16 + 0.5))));
        root.put("entities", entities);

        root.put("Heightmaps", new Tag.CompoundTag().put("MOTION_BLOCKING", new Tag.LongArrayTag(new long[37])));
        root.put("InhabitedTime", new Tag.LongTag(seed * 20L));
        return root;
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
