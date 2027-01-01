package dev.chunkfold.core.world;

import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.sem.ChunkSem;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Compares two Anvil region folders chunk by chunk using semantic NBT hashes. */
public final class RegionComparer {
    public record Result(long filesA, long filesB, long chunksA, long chunksB, long compared, long mismatches,
                         long missing, long extra, long timestampMismatches, long skippedRegen,
                         List<String> details) {
        public boolean ok() {
            return mismatches == 0 && missing == 0 && extra == 0;
        }
    }

    private RegionComparer() {
    }

    public static Result compare(Path dirA, Path dirB) throws IOException {
        return compare(dirA, dirB, 0);
    }

    /**
     * Compares with optional stripping of derived fields (ChunkSem.STRIP_LIGHT / STRIP_HEIGHTMAPS)
     * so an unpacked stripped chunk can be checked against the original source chunk.
     */
    public static Result compare(Path dirA, Path dirB, int stripFlags) throws IOException {
        return compare(dirA, dirB, stripFlags, Set.of());
    }

    /**
     * allowMissing holds "x,z" global chunk coordinates that may legitimately be absent in B
     * (terrain-diff regen markers: the export omits them and the game regenerates the chunk).
     */
    public static Result compare(Path dirA, Path dirB, int stripFlags, Set<String> allowMissing) throws IOException {
        List<Path> filesA = listMca(dirA);
        List<Path> filesB = listMca(dirB);
        Set<String> namesB = new HashSet<>();
        for (Path p : filesB) {
            namesB.add(p.getFileName().toString());
        }
        long chunksA = 0;
        long chunksB = 0;
        long compared = 0;
        long mismatches = 0;
        long missing = 0;
        long extra = 0;
        long timestampMismatches = 0;
        long skippedRegen = 0;
        List<String> details = new ArrayList<>();

        for (Path a : filesA) {
            int[] c = RegionFiles.parseCoords(a);
            if (c == null) {
                continue;
            }
            ResultSet ra = read(a, c[0], c[1], stripFlags);
            chunksA += ra.hashes.size();
            Path b = dirB.resolve(a.getFileName());
            if (!Files.isRegularFile(b)) {
                missing += ra.hashes.size();
                if (details.size() < 20) {
                    details.add(a.getFileName() + ": missing in B (" + ra.hashes.size() + " chunks)");
                }
                continue;
            }
            ResultSet rb = read(b, c[0], c[1], stripFlags);
            chunksB += rb.hashes.size();
            for (Map.Entry<String, String> e : ra.hashes.entrySet()) {
                String got = rb.hashes.get(e.getKey());
                if (got == null) {
                    if (isAllowedMissing(e.getKey(), c, allowMissing)) {
                        skippedRegen++;
                    } else {
                        missing++;
                        if (details.size() < 20) {
                            details.add(a.getFileName() + " " + e.getKey() + ": missing in B");
                        }
                    }
                } else if (!got.equals(e.getValue())) {
                    mismatches++;
                    if (details.size() < 20) {
                        details.add(a.getFileName() + " " + e.getKey() + ": semantic hash mismatch");
                    }
                } else {
                    compared++;
                    Integer ta = ra.timestamps.get(e.getKey());
                    Integer tb = rb.timestamps.get(e.getKey());
                    if (ta != null && tb != null && !ta.equals(tb)) {
                        timestampMismatches++;
                    }
                }
            }
            for (String pos : rb.hashes.keySet()) {
                if (!ra.hashes.containsKey(pos)) {
                    extra++;
                    if (details.size() < 20) {
                        details.add(a.getFileName() + " " + pos + ": extra chunk in B");
                    }
                }
            }
        }
        for (Path b : filesB) {
            if (namesB.contains(b.getFileName().toString()) && Files.exists(dirA.resolve(b.getFileName()))) {
                continue;
            }
            int[] c = RegionFiles.parseCoords(b);
            if (c == null) {
                continue;
            }
            ResultSet rb = read(b, c[0], c[1], stripFlags);
            chunksB += rb.hashes.size();
            extra += rb.hashes.size();
            if (rb.hashes.size() > 0 && details.size() < 20) {
                details.add(b.getFileName() + ": whole file only in B (" + rb.hashes.size() + " chunks)");
            }
        }
        return new Result(filesA.size(), filesB.size(), chunksA, chunksB, compared, mismatches, missing, extra,
                timestampMismatches, skippedRegen, details);
    }

    private static boolean isAllowedMissing(String localPos, int[] regionCoords, Set<String> allowMissing) {
        if (allowMissing.isEmpty()) {
            return false;
        }
        int comma = localPos.indexOf(',');
        if (comma <= 0) {
            return false;
        }
        int lx = Integer.parseInt(localPos.substring(0, comma));
        int lz = Integer.parseInt(localPos.substring(comma + 1));
        return allowMissing.contains((regionCoords[0] * 32 + lx) + "," + (regionCoords[1] * 32 + lz));
    }

    private record ResultSet(Map<String, String> hashes, Map<String, Integer> timestamps) {
    }

    private static ResultSet read(Path file, int rx, int rz, int stripFlags) throws IOException {
        Map<String, String> hashes = new HashMap<>();
        Map<String, Integer> timestamps = new HashMap<>();
        RegionFileReader.Result r = RegionFileReader.read(file, rx, rz);
        for (RegionChunk c : r.chunks()) {
            String hash = ChunkSem.semanticHash(c.nbt(), stripFlags);
            String pos = c.localX() + "," + c.localZ();
            hashes.put(pos, hash);
            timestamps.put(pos, c.timestamp());
        }
        return new ResultSet(hashes, timestamps);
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

    public static String describe(Result r) {
        return "chunksA=" + r.chunksA() + " chunksB=" + r.chunksB() + " compared=" + r.compared()
                + " mismatches=" + r.mismatches() + " missing=" + r.missing() + " extra=" + r.extra()
                + " timestampMismatches=" + r.timestampMismatches()
                + (r.skippedRegen() > 0 ? " skippedRegen=" + r.skippedRegen() : "");
    }
}
