package dev.chunkfold.core;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.world.RegionComparer;
import dev.chunkfold.core.world.WorldConverter;
import dev.chunkfold.core.world.WorldExporter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** World-level conversion / export tests on a synthetic vanilla world. */
final class WorldTests {
    private WorldTests() {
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

    static void convertExportRoundtrip() throws Exception {
        Path dir = Files.createTempDirectory("chunkfold-worldtest-");
        try {
            Path world = dir.resolve("world");
            writeDim(world, "", 6, 100);
            writeDim(world, "DIM-1", 3, 200);
            writeDim(world, "entities", 2, 300);
            Files.createDirectories(world.resolve("poi"));
            Files.write(world.resolve("poi/r.0.0.mca"), new byte[0]);
            Files.createDirectories(world.resolve("data"));
            Files.writeString(world.resolve("data/raids.dat"), "raids");
            Files.createDirectories(world.resolve("playerdata"));
            Files.write(world.resolve("playerdata/p.dat"), new byte[]{9, 8, 7});
            Files.write(world.resolve("level.dat"), new byte[]{1, 2, 3, 4, 5});

            WorldConverter.Result cr = WorldConverter.convert(world, null);
            eq(11L, cr.records(), "converted record count");
            check(!Files.exists(world.resolve("region")), "overworld region must be moved to backup");
            check(!Files.exists(world.resolve("DIM-1").resolve("region")), "nether region must be moved");
            check(!Files.exists(world.resolve("entities")), "entities folder must be moved");
            check(!Files.exists(world.resolve("poi")), "poi folder must be moved");
            check(Files.exists(cr.backupDir().resolve("region").resolve("r.0.0.mca")), "backup overworld region");
            check(Files.exists(cr.backupDir().resolve("DIM-1").resolve("region").resolve("r.0.0.mca")), "backup nether region");
            check(Files.exists(cr.backupDir().resolve("entities").resolve("r.0.0.mca")), "backup entities");
            check(Files.exists(cr.backupDir().resolve("poi").resolve("r.0.0.mca")), "backup poi");
            check(Files.exists(world.resolve("level.dat")) && Files.exists(world.resolve("data").resolve("raids.dat")), "non storage entries stay in place");

            boolean threw = false;
            try {
                WorldConverter.convert(world, null);
            } catch (IOException e) {
                threw = true;
            }
            check(threw, "converting an already converted world must fail");

            Path out = dir.resolve("exported");
            WorldExporter.Result er = WorldExporter.export(world, out, null);
            eq(11L, er.chunks(), "exported chunk count");

            RegionComparer.Result rc = RegionComparer.compare(cr.backupDir().resolve("region"), out.resolve("region"));
            check(rc.ok(), "overworld compare: " + RegionComparer.describe(rc));
            eq(6L, rc.compared(), "overworld compared");
            eq(0L, rc.timestampMismatches(), "timestamps preserved in overworld");

            RegionComparer.Result rn = RegionComparer.compare(cr.backupDir().resolve("DIM-1").resolve("region"), out.resolve("DIM-1").resolve("region"));
            check(rn.ok(), "nether compare: " + RegionComparer.describe(rn));
            eq(3L, rn.compared(), "nether compared");

            RegionComparer.Result re = RegionComparer.compare(cr.backupDir().resolve("entities"), out.resolve("entities"));
            check(re.ok(), "entities compare: " + RegionComparer.describe(re));
            eq(2L, re.compared(), "entities compared");

            check(Arrays.equals(Files.readAllBytes(world.resolve("level.dat")), Files.readAllBytes(out.resolve("level.dat"))), "level.dat copied");
            check(Files.exists(out.resolve("data").resolve("raids.dat")) && Files.exists(out.resolve("playerdata").resolve("p.dat")), "data folders copied");
            check(!Files.exists(out.resolve("chunkfold")), "export must not contain chunkfold");

            threw = false;
            try {
                WorldExporter.export(world, out, null);
            } catch (IOException e) {
                threw = true;
            }
            check(threw, "export into an existing target must fail");
        } finally {
            deleteQuietly(dir);
        }
    }

    private static void writeDim(Path world, String rel, int chunks, int seedBase) throws Exception {
        Path kindDir;
        if (rel.isEmpty()) {
            kindDir = world.resolve("region");
        } else if (rel.equals("entities")) {
            kindDir = world.resolve("entities");
        } else {
            kindDir = world.resolve(rel).resolve("region");
        }
        List<RawChunk> list = new ArrayList<>();
        for (int i = 0; i < chunks; i++) {
            Tag.CompoundTag root = new Tag.CompoundTag();
            root.putInt("DataVersion", 3955);
            root.putInt("xPos", i);
            root.putInt("zPos", 0);
            root.putString("Status", "minecraft:full");
            root.putInt("marker", seedBase + i);
            list.add(new RawChunk(i, 0, seedBase + i, NbtWriter.writeRoot(root)));
        }
        RegionFileWriter.write(kindDir.resolve("r.0.0.mca"), 0, 0, list);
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
