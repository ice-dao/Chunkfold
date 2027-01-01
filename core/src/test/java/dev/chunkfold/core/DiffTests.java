package dev.chunkfold.core;

import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;
import dev.chunkfold.core.sem.ChunkContent;
import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.store.StoreConfig;
import dev.chunkfold.core.store.StoreVerifier;
import dev.chunkfold.core.world.GenFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.zip.GZIPOutputStream;

/** P4 terrain diff core tests: content hashing, regen markers, fingerprints, zero-loss drill. */
final class DiffTests {
    private DiffTests() {
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static Path tmp(String name) throws IOException {
        return Files.createTempDirectory("chunkfold-" + name + "-");
    }

    private static void deleteTree(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static StoreConfig cfg(int flags) {
        return StoreConfig.defaults().withFlags(flags);
    }

    /** A chunk equal to generator output for the synthetic test world. */
    private static CompoundTag generated(int x, int z, int seed) {
        return SemTests.chunk(x, z, seed, 4, true, true);
    }

    /** A chunk with player modifications on top of the generated one. */
    private static CompoundTag modified(CompoundTag base, String blockName) {
        CompoundTag copy = clone(base);
        CompoundTag sec = (CompoundTag) copy.getList("sections").get(0);
        CompoundTag bs = sec.getCompound("block_states");
        bs.getList("palette").items().set(0, new CompoundTag().putString("Name", blockName));
        return copy;
    }

    private static CompoundTag clone(CompoundTag root) {
        byte[] bytes = NbtWriter.writeRoot(root);
        return dev.chunkfold.core.nbt.NbtReader.readRoot(bytes);
    }

    private static byte[] nbt(CompoundTag t) {
        return NbtWriter.writeRoot(t);
    }

    static void contentHashing() {
        CompoundTag base = generated(0, 0, 11);
        String h0 = ChunkContent.hash(base);

        // volatile bookkeeping must not change the content hash
        CompoundTag meta = clone(base);
        meta.putLong("LastUpdate", 987654321L);
        meta.putLong("InhabitedTime", 12345L);
        meta.putByte("isLightOn", 0);
        meta.putString("Status", "minecraft:full");
        meta.remove("Heightmaps");
        for (Tag t : meta.getList("sections").items()) {
            CompoundTag sec = (CompoundTag) t;
            sec.remove("SkyLight");
            sec.remove("BlockLight");
        }
        check(ChunkContent.hash(meta).equals(h0), "metadata/light/heightmaps must not affect content hash");

        // block changes must change the hash
        CompoundTag edited = modified(base, "minecraft:gold_block");
        check(!ChunkContent.hash(edited).equals(h0), "block edit must change content hash");

        // block entity changes must change the hash
        CompoundTag withBe = clone(base);
        ListTag be = new ListTag(Tag.COMPOUND);
        be.add(new CompoundTag().putString("id", "minecraft:chest").putInt("x", 1).putInt("y", 64).putInt("z", 1));
        withBe.put("block_entities", be);
        check(!ChunkContent.hash(withBe).equals(h0), "block entity must change content hash");
    }

    static void regenMarkers() throws Exception {
        Path dir = tmp("diff-markers");
        try {
            Path storeDir = dir.resolve("store");
            String k1 = SemTests.chunkKey(1, 1);
            String k2 = SemTests.chunkKey(2, 2);
            CompoundTag c1 = generated(1, 1, 21);
            CompoundTag c2 = generated(2, 2, 22);
            String h1 = ChunkContent.hash(c1);
            try (ChunkStore store = ChunkStore.create(storeDir, cfg(ChunkSem.STRIP_LIGHT | ChunkSem.STRIP_HEIGHTMAPS))) {
                store.put(k1, nbt(c1), 100);
                store.put(k2, nbt(c2), 100);
                store.markRegen(k1, h1, 200);
                check(store.regenCount() == 1, "one marker after markRegen");
                check(store.get(k1) == null, "marked chunk reads as absent (game regenerates)");
                check(store.get(k2) != null, "unmarked chunk still readable");
                check(!store.keys().contains(k1), "chunk record removed when marked");
                check(store.keys().contains(ChunkStore.REGEN_PREFIX + k1), "marker record stored under reserved prefix");

                int liveBefore = store.keys().size();
                long storedBefore = store.stats().liveStoredBytes();
                // the game re-saves the pure generated chunk -> write must be swallowed, marker kept
                store.put(k1, nbt(clone(c1)), 300);
                check(store.regenCount() == 1, "marker kept after equal re-save");
                check(store.get(k1) == null, "still marked after equal re-save");
                check(store.keys().size() == liveBefore, "no chunk record written for equal re-save");
                check(store.stats().liveStoredBytes() == storedBefore, "no bytes appended for equal re-save");

                // a modified chunk must replace the marker with a real record
                CompoundTag edited = modified(c1, "minecraft:diamond_block");
                store.put(k1, nbt(edited), 400);
                check(store.regenCount() == 0, "marker cleared when content differs");
                check(store.get(k1) != null, "modified chunk stored normally");
                String hEdited = ChunkContent.hash(store.get(k1));
                check(hEdited.equals(ChunkContent.hash(edited)), "stored modified chunk content intact");
            }
            // reopen: markers come back from the pack files, equal re-save still swallowed
            try (ChunkStore store = ChunkStore.open(storeDir)) {
                store.markRegen(k2, ChunkContent.hash(c2), 500);
            }
            try (ChunkStore store = ChunkStore.open(storeDir)) {
                check(store.regenCount() == 1, "marker survives reopen");
                check(store.get(k2) == null, "marker effective after reopen");
                check(store.get(k1) != null, "normal record survives reopen");
                int live = store.keys().size();
                store.put(k2, nbt(clone(c2)), 600);
                check(store.keys().size() == live && store.regenCount() == 1, "equal re-save after reopen swallowed");

                // compaction keeps markers and keeps swallowing
                store.compact(3);
                check(store.regenCount() == 1, "marker kept by compaction");
                check(store.regenHash(k2) != null, "marker hash readable after compaction");
                check(store.get(k2) == null, "marker effective after compaction");
                store.put(k2, nbt(clone(c2)), 700);
                check(store.regenCount() == 1, "equal re-save after compaction swallowed");
                check(store.get(k1) != null, "normal record intact after compaction");
            }
            check(StoreVerifier.verify(storeDir).ok(), "verify passes with markers");
        } finally {
            deleteTree(dir);
        }
    }

    private static Path writeTestWorld(Path world, long seed, boolean extraDatapack) throws IOException {
        Files.createDirectories(world);
        CompoundTag data = new CompoundTag();
        data.putInt("DataVersion", 3955);
        data.put("Version", new CompoundTag().putInt("Id", 3955).putString("Name", "1.21.1").putString("Series", "main").putByte("Snapshot", 0));
        CompoundTag wgs = new CompoundTag();
        wgs.putLong("seed", seed);
        wgs.putByte("generate_features", 1);
        wgs.putByte("bonus_chest", 0);
        CompoundTag dims = new CompoundTag();
        dims.put("minecraft:overworld", new CompoundTag()
                .putString("type", "minecraft:overworld")
                .put("generator", new CompoundTag().putString("type", "minecraft:noise").putString("settings", "minecraft:overworld")));
        wgs.put("dimensions", dims);
        data.put("WorldGenSettings", wgs);
        data.put("DataPacks", new CompoundTag()
                .put("Enabled", new ListTag(Tag.STRING).add(new Tag.StringTag("vanilla")))
                .put("Disabled", new ListTag(Tag.STRING)));
        data.put("enabled_features", new ListTag(Tag.STRING).add(new Tag.StringTag("minecraft:vanilla")));
        CompoundTag root = new CompoundTag();
        root.put("Data", data);
        try (GZIPOutputStream out = new GZIPOutputStream(Files.newOutputStream(world.resolve("level.dat")))) {
            out.write(nbt(root));
        }
        Path dp = world.resolve("datapacks");
        Files.createDirectories(dp);
        if (extraDatapack) {
            Files.writeString(dp.resolve("extra.txt"), "hello");
        }
        return world;
    }

    static void fingerprintSensitivity() throws Exception {
        Path dir = tmp("diff-fp");
        try {
            Path world = writeTestWorld(dir.resolve("world"), 4242L, false);
            GenFingerprint.Result base = GenFingerprint.compute(world, "mods=a@1");
            GenFingerprint.Result again = GenFingerprint.compute(world, "mods=a@1");
            check(base.sha256().equals(again.sha256()), "fingerprint deterministic");

            check(!GenFingerprint.compute(world, "mods=a@2").sha256().equals(base.sha256()), "mod list hash matters");

            Files.writeString(world.resolve("datapacks").resolve("extra.txt"), "x");
            GenFingerprint.Result dp = GenFingerprint.compute(world, "mods=a@1");
            check(!dp.sha256().equals(base.sha256()), "datapack file matters");
            check(!dp.parts().get("datapackFiles").equals(base.parts().get("datapackFiles")), "datapack part changed");
            Files.delete(world.resolve("datapacks").resolve("extra.txt"));

            writeTestWorld(world, 9999L, false);
            GenFingerprint.Result seeded = GenFingerprint.compute(world, "mods=a@1");
            check(!seeded.sha256().equals(base.sha256()), "seed change matters");
            check(!seeded.parts().get("worldGenSettings").equals(base.parts().get("worldGenSettings")), "worldGenSettings part changed");
        } finally {
            deleteTree(dir);
        }
    }

    /**
     * Zero-loss drill: tampering the generator fingerprint must be detected and leave every
     * marker and record intact; restoring the world makes diffing valid again.
     */
    static void zeroLossDrill() throws Exception {
        Path dir = tmp("diff-drill");
        try {
            Path world = writeTestWorld(dir.resolve("world"), 777L, false);
            Path storeDir = world.resolve("chunkfold");
            String fp = GenFingerprint.compute(world, "mods=x@1").sha256();
            String kNormal = SemTests.chunkKey(0, 0);
            String kMarked = SemTests.chunkKey(5, 5);
            CompoundTag normal = generated(0, 0, 1);
            CompoundTag regen = generated(5, 5, 5);
            String regenHash = ChunkContent.hash(regen);

            try (ChunkStore store = ChunkStore.create(storeDir, cfg(ChunkSem.STRIP_LIGHT | ChunkSem.STRIP_HEIGHTMAPS))) {
                store.put(kNormal, nbt(normal), 10);
                store.put(kMarked, nbt(regen), 10);
                store.enableDiff(fp);
                store.markRegen(kMarked, regenHash, 20);
                check(store.regenCount() == 1, "precondition: one marker");
                check(GenFingerprint.check(store, world, "mods=x@1").match(), "matching fingerprint");
                check(!GenFingerprint.check(store, world, "mods=x@2").match(), "mod change detected");
            }

            // tamper: different seed on disk
            writeTestWorld(world, 778L, false);
            try (ChunkStore store = ChunkStore.open(storeDir)) {
                check((store.config().flags() & ChunkSem.DIFF_TERRAIN) != 0, "diff flag persisted");
                check(store.genFingerprint().equals(fp), "fingerprint persisted");
                GenFingerprint.Check c = GenFingerprint.check(store, world, "mods=x@1");
                check(!c.match(), "tampered seed must be detected");
                // zero loss: nothing was removed or rewritten by the mismatch check
                check(store.regenCount() == 1, "marker intact after mismatch detection");
                check(store.regenHash(kMarked).equals(regenHash), "marker hash intact");
                check(store.get(kNormal) != null, "normal record intact");
                check(store.get(kMarked) == null, "marker still behaves as marker");
            }

            // restore the original world: diffing valid again, no data lost
            writeTestWorld(world, 777L, false);
            try (ChunkStore store = ChunkStore.open(storeDir)) {
                check(GenFingerprint.check(store, world, "mods=x@1").match(), "restored world matches again");
                check(store.regenCount() == 1, "marker still present");
                check(ChunkContent.hash(store.get(kNormal)).equals(ChunkContent.hash(normal)), "normal record byte-content intact");
                // seal-equivalent: materialised record replaces marker
                store.clearRegen(kMarked);
                store.put(kMarked, nbt(clone(regen)), 30);
                check(store.regenCount() == 0, "marker cleared");
                check(ChunkContent.hash(store.get(kMarked)).equals(regenHash), "materialised chunk content equals generator output");
                store.disableDiff();
                check((store.config().flags() & ChunkSem.DIFF_TERRAIN) == 0, "diff disabled");
                check(store.genFingerprint().isEmpty(), "fingerprint cleared on disable");
            }
        } finally {
            deleteTree(dir);
        }
    }
}
