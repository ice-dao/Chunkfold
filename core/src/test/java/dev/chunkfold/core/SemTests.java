package dev.chunkfold.core;

import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;
import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.Codecs;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreVerifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** P3 semantic layer tests: section dedup, light/heightmap stripping, dict, GC. */
final class SemTests {
    private SemTests() {
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static StoreConfig cfg(int flags) {
        return StoreConfig.defaults().withFlags(flags);
    }

    /** Chunk with deterministic section contents derived from {@code contentSeed}; large enough to be deduped. */
    static CompoundTag chunk(int chunkX, int chunkZ, int contentSeed, int sectionCount, boolean withLight, boolean withHeightmaps) {
        CompoundTag root = new CompoundTag();
        root.putInt("DataVersion", 3955);
        root.putInt("xPos", chunkX);
        root.putInt("zPos", chunkZ);
        root.putInt("yPos", -4);
        root.putString("Status", "minecraft:full");
        root.putByte("isLightOn", 1);
        root.putLong("InhabitedTime", 0L);
        Random rnd = new Random(contentSeed * 7919L + 13);
        ListTag sections = new ListTag(Tag.COMPOUND);
        for (int s = 0; s < sectionCount; s++) {
            CompoundTag sec = new CompoundTag();
            sec.putByte("Y", (byte) (s - 4));
            sec.putByte("block_count", (byte) 0);
            CompoundTag blockStates = new CompoundTag();
            ListTag palette = new ListTag(Tag.COMPOUND);
            palette.add(new CompoundTag().putString("Name", "minecraft:stone"));
            palette.add(new CompoundTag().putString("Name", "minecraft:dirt").put("Properties", new CompoundTag().putString("axis", "y")));
            palette.add(new CompoundTag().putString("Name", "minecraft:oak_stairs").put("Properties", new CompoundTag().putString("facing", "north").putString("half", "bottom")));
            blockStates.put("palette", palette);
            long[] data = new long[256];
            for (int i = 0; i < data.length; i++) {
                data[i] = rnd.nextLong();
            }
            blockStates.put("data", new Tag.LongArrayTag(data));
            sec.put("block_states", blockStates);
            CompoundTag biomes = new CompoundTag();
            biomes.put("palette", new ListTag(Tag.STRING).add(new Tag.StringTag("minecraft:plains")).add(new Tag.StringTag("minecraft:river")));
            biomes.put("data", new Tag.LongArrayTag(new long[]{rnd.nextLong(), rnd.nextLong(), rnd.nextLong()}));
            sec.put("biomes", biomes);
            if (withLight) {
                byte[] sky = new byte[2048];
                byte[] block = new byte[2048];
                for (int i = 0; i < 2048; i++) {
                    sky[i] = (byte) ((i / 32) % 16);
                    block[i] = (byte) (i % 7 == 0 ? (i & 0x0F) : 0);
                }
                sec.put("SkyLight", new Tag.ByteArrayTag(sky));
                sec.put("BlockLight", new Tag.ByteArrayTag(block));
            }
            sections.add(sec);
        }
        root.put("sections", sections);
        if (withHeightmaps) {
            CompoundTag hm = new CompoundTag();
            long[] vals = new long[37];
            for (int i = 0; i < vals.length; i++) {
                vals[i] = (long) (i * 0x0101010101010101L + contentSeed);
            }
            hm.put("MOTION_BLOCKING", new Tag.LongArrayTag(vals));
            hm.put("WORLD_SURFACE", new Tag.LongArrayTag(vals));
            root.put("Heightmaps", hm);
        }
        return root;
    }

    static String chunkKey(int x, int z) {
        return "minecraft:overworld/region/" + x + "/" + z;
    }

    private static Path tmp(String name) throws IOException {
        Path dir = Files.createTempDirectory("chunkfold-" + name + "-");
        return dir;
    }

    private static void deleteTree(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    /** Dedup alone must be lossless: get() returns the exact same chunk tree. */
    static void dedupLossless() throws Exception {
        Path dir = tmp("sem-dedup");
        try {
            Map<String, String> expected = new HashMap<>();
            Set<String> referencedHashes = new HashSet<>();
            long totalSections = 0;
            try (ChunkStore store = ChunkStore.create(dir.resolve("store"), cfg(ChunkSem.DEDUP_SECTIONS))) {
                for (int i = 0; i < 24; i++) {
                    // 24 chunks but only 4 distinct section contents -> 6x sharing
                    CompoundTag root = chunk(i % 6, i / 6, i % 4, 5, true, true);
                    String key = chunkKey(i % 6, i / 6);
                    byte[] raw = NbtWriter.writeRoot(root);
                    store.put(key, raw, 1000 + i);
                    expected.put(key, NbtHash.semanticHash(root));
                    totalSections += 5;
                }
                store.flush();
                int blobs = 0;
                int normalized = 0;
                for (String k : store.keys()) {
                    ChunkStore.Location loc = store.meta(k);
                    if (k.startsWith(ChunkSem.BLOB_PREFIX)) {
                        blobs++;
                    } else {
                        if ((loc.flags() & ChunkStore.FLAG_NORMALIZED) != 0) {
                            normalized++;
                            byte[] stored = store.get(k);
                            check(stored != null, "normalized record readable");
                        }
                    }
                }
                check(normalized == 24, "all chunk records normalized, got " + normalized);
                check(blobs > 0 && blobs <= 4 * 5, "blobs must be shared: unique blobs=" + blobs + " for " + totalSections + " sections");
            }
            // reopen: index rebuild must restore flags and resolve refs from packs
            try (ChunkStore store = ChunkStore.open(dir.resolve("store"))) {
                for (Map.Entry<String, String> e : expected.entrySet()) {
                    byte[] raw = store.get(e.getKey());
                    check(raw != null, "chunk present after reopen: " + e.getKey());
                    String hash = NbtHash.semanticHash(NbtReader.readRoot(raw));
                    check(hash.equals(e.getValue()), "lossless dedup roundtrip for " + e.getKey());
                    // marker tag must be removed from the restored tree
                    CompoundTag restored = NbtReader.readRoot(raw);
                    check(!restored.contains(ChunkSem.MARKER_KEY), "marker tag removed on restore");
                }
            }
            StoreVerifier.Report rep = StoreVerifier.verify(dir.resolve("store"));
            check(rep.ok(), "verify after dedup must pass: " + rep.notes());
        } finally {
            deleteTree(dir);
        }
    }

    /** Stripping light/heightmaps must equal comparing the original with the same strip mask. */
    static void stripLightAndHeightmaps() throws Exception {
        Path dir = tmp("sem-strip");
        try {
            CompoundTag root = chunk(3, -2, 42, 6, true, true);
            String originalHash = ChunkSem.semanticHash(root, 0);
            String strippedHash = ChunkSem.semanticHash(root, ChunkSem.STRIP_LIGHT | ChunkSem.STRIP_HEIGHTMAPS);
            check(!originalHash.equals(strippedHash), "stripping must change the tree");
            byte[] raw = NbtWriter.writeRoot(root);
            int flags = ChunkSem.ALL;
            try (ChunkStore store = ChunkStore.create(dir.resolve("store"), cfg(flags))) {
                store.put(chunkKey(3, -2), raw, 5);
                // non-chunk record (entities style) must pass through untouched
                CompoundTag entities = new CompoundTag();
                entities.putInt("DataVersion", 3955);
                entities.put("Position", new Tag.IntArrayTag(new int[]{3, -2}));
                entities.put("Entities", new ListTag(Tag.COMPOUND));
                byte[] entRaw = NbtWriter.writeRoot(entities);
                store.put("minecraft:overworld/entities/3/-2", entRaw, 5);
                check(store.meta("minecraft:overworld/entities/3/-2").flags() == 0, "entities record not normalized");
                check(java.util.Arrays.equals(entRaw, store.get("minecraft:overworld/entities/3/-2")), "entities payload untouched");

                byte[] out = store.get(chunkKey(3, -2));
                CompoundTag restored = NbtReader.readRoot(out);
                check(!restored.contains("Heightmaps"), "heightmaps stripped");
                check(restored.getByte("isLightOn", (byte) 1) == 0, "isLightOn cleared");
                check(!restored.contains(ChunkSem.MARKER_KEY), "marker removed");
                for (Tag t : restored.getList("sections").items()) {
                    CompoundTag sec = (CompoundTag) t;
                    check(!sec.contains("SkyLight") && !sec.contains("BlockLight"), "light arrays stripped");
                    check(sec.contains("block_states"), "block_states preserved");
                }
                check(ChunkSem.semanticHash(restored, ChunkSem.STRIP_MASK).equals(strippedHash),
                        "stripped chunk must equal original under the same strip mask");
            }
        } finally {
            deleteTree(dir);
        }
    }

    static void dictionaryCompactAndGc() throws Exception {
        Path dir = tmp("sem-dict");
        Path storeDir = dir.resolve("store");
        try {
            Map<String, String> expected = new HashMap<>();
            int flags = ChunkSem.ALL;
            try (ChunkStore store = ChunkStore.create(storeDir, cfg(flags))) {
                for (int i = 0; i < 12; i++) {
                    CompoundTag root = chunk(i, 0, 100 + i, 4, true, true);
                    byte[] raw = NbtWriter.writeRoot(root);
                    store.put(chunkKey(i, 0), raw, 2000 + i);
                    expected.put(chunkKey(i, 0), ChunkSem.semanticHash(root, ChunkSem.STRIP_MASK));
                }
                store.flush();
                // overwrite chunk 7 with brand new content -> its old unique section blobs become orphans
                CompoundTag replaced = chunk(7, 0, 999, 4, true, true);
                store.put(chunkKey(7, 0), NbtWriter.writeRoot(replaced), 3000);
                expected.put(chunkKey(7, 0), ChunkSem.semanticHash(replaced, ChunkSem.STRIP_MASK));
                int blobsBefore = countBlobs(store);

                ChunkStore.DictResult dr = store.trainDict(4096, 8L * 1024 * 1024, 100);
                check(dr.dictBytes() > 0, "dictionary trained");
                check(store.hasDictionary(), "store reports dictionary");
                check(Files.isRegularFile(storeDir.resolve(ChunkStore.DICT_FILE)), "dict.bin written");
                boolean refused = false;
                try {
                    store.trainDict(4096, 8L * 1024 * 1024, 100);
                } catch (IOException e) {
                    refused = true;
                }
                check(refused, "second trainDict must be refused");

                // new write after training must use the dictionary codec
                CompoundTag late = chunk(20, 0, 555, 4, true, true);
                store.put(chunkKey(20, 0), NbtWriter.writeRoot(late), 4000);
                expected.put(chunkKey(20, 0), ChunkSem.semanticHash(late, ChunkSem.STRIP_MASK));
                check(store.meta(chunkKey(20, 0)).codec() == Codecs.ZSTD_DICT, "post-training write uses zstd-dict");

                int blobsPreCompact = countBlobs(store);
                ChunkStore.CompactResult cr = store.compact(5);
                check(cr.droppedOrphanBlobs() >= 1, "compaction dropped orphan blobs, got " + cr.droppedOrphanBlobs());
                int blobsAfter = countBlobs(store);
                check(blobsAfter == blobsPreCompact - cr.droppedOrphanBlobs(),
                        "blob count after GC: before=" + blobsPreCompact + " after=" + blobsAfter + " dropped=" + cr.droppedOrphanBlobs());
                check(blobsAfter < blobsBefore + 4, "orphans from the overwritten chunk must be gone");
                for (Map.Entry<String, String> e : expected.entrySet()) {
                    check(store.meta(e.getKey()).codec() == Codecs.ZSTD_DICT, "compacted frame uses dictionary codec");
                }
            }
            // reopen with dictionary present
            try (ChunkStore store = ChunkStore.open(storeDir)) {
                check(store.hasDictionary(), "dictionary loaded on open");
                for (Map.Entry<String, String> e : expected.entrySet()) {
                    byte[] raw = store.get(e.getKey());
                    check(raw != null, "record readable after compact: " + e.getKey());
                    check(ChunkSem.semanticHash(raw, ChunkSem.STRIP_MASK).equals(e.getValue()),
                            "content intact after compact+dict for " + e.getKey());
                }
            }
            StoreVerifier.Report rep = StoreVerifier.verify(storeDir);
            check(rep.ok(), "verify with dictionary must pass: " + rep.notes());

            // missing dict.bin must prevent opening rather than silently corrupting
            Files.delete(storeDir.resolve(ChunkStore.DICT_FILE));
            boolean failedOpen = false;
            try {
                ChunkStore.open(storeDir);
            } catch (IOException e) {
                failedOpen = true;
            }
            check(failedOpen, "open must fail when dict.bin is missing");
        } finally {
            deleteTree(dir);
        }
    }

    static void missingBlobFailsLoudly() throws Exception {
        Path dir = tmp("sem-missing");
        try (ChunkStore store = ChunkStore.create(dir.resolve("store"), cfg(ChunkSem.DEDUP_SECTIONS))) {
            CompoundTag root = chunk(0, 0, 7, 3, true, true);
            store.put(chunkKey(0, 0), NbtWriter.writeRoot(root), 1);
            String blobKey = null;
            for (String k : store.keys()) {
                if (k.startsWith(ChunkSem.BLOB_PREFIX)) {
                    blobKey = k;
                    break;
                }
            }
            check(blobKey != null, "expected at least one section blob");
            check(store.delete(blobKey), "blob deleted");
            boolean threw = false;
            try {
                store.get(chunkKey(0, 0));
            } catch (IOException e) {
                threw = true;
            }
            check(threw, "reading a chunk with a missing section blob must fail loudly");
        } finally {
            deleteTree(dir);
        }
    }

    static void flagsParsing() {
        check(ChunkSem.parseFlags("dedup") == ChunkSem.DEDUP_SECTIONS, "dedup");
        check(ChunkSem.parseFlags("dedup,light,heightmaps") == ChunkSem.ALL, "combo");
        check(ChunkSem.parseFlags("all") == ChunkSem.ALL, "all");
        check(ChunkSem.parseFlags("7") == ChunkSem.ALL, "bitmask");
        check(ChunkSem.parseFlags("none") == 0, "none");
        check(ChunkSem.flagsName(ChunkSem.ALL).equals("dedup+stripLight+stripHeightmaps"), "flag names");
    }

    private static int countBlobs(ChunkStore store) {
        int blobs = 0;
        List<String> keys = new ArrayList<>(store.keys());
        for (String k : keys) {
            if (k.startsWith(ChunkSem.BLOB_PREFIX)) {
                blobs++;
            }
        }
        return blobs;
    }
}
