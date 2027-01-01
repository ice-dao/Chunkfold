package dev.chunkfold.core.rt;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * P0 round-trip harness: region folder -> decode all chunks -> semantic hash ->
 * write fresh region files with our own Anvil writer -> re-read -> compare
 * hashes per chunk position. Works fully offline, no game required.
 */
public final class RoundTrip {
    public record Result(long files, long chunks, long mismatches, long missing, long extra, long errors,
                         long inBytes, long outBytes, List<String> details) {
        public boolean ok() {
            return mismatches == 0 && missing == 0 && extra == 0 && errors == 0;
        }
    }

    private RoundTrip() {
    }

    public static Result run(Path inDir, Path outDir, int limit, String onlyRegex) throws IOException {
        Pattern only = onlyRegex == null || onlyRegex.isBlank() ? null : Pattern.compile(onlyRegex);
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(inDir, "*.mca")) {
            for (Path p : ds) {
                if (only == null || only.matcher(p.getFileName().toString()).find()) {
                    files.add(p);
                }
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        Files.createDirectories(outDir);

        long fileCount = 0, chunkCount = 0, mismatches = 0, missing = 0, extra = 0, errors = 0;
        long inBytes = 0, outBytes = 0;
        List<String> details = new ArrayList<>();
        long remaining = limit <= 0 ? Long.MAX_VALUE : limit;

        for (Path inFile : files) {
            if (remaining <= 0) {
                break;
            }
            int[] coords = RegionFiles.parseCoords(inFile);
            if (coords == null) {
                errors++;
                details.add(inFile.getFileName() + ": file name is not r.<x>.<z>.mca");
                continue;
            }
            int rx = coords[0], rz = coords[1];
            RegionFileReader.Result in = RegionFileReader.read(inFile, rx, rz);
            for (String err : in.errors()) {
                errors++;
                if (details.size() < 40) {
                    details.add(inFile.getFileName() + ": read error: " + err);
                }
            }

            Map<Long, String> before = new LinkedHashMap<>();
            List<RawChunk> raw = new ArrayList<>();
            for (RegionChunk c : in.chunks()) {
                if (remaining <= 0) {
                    break;
                }
                remaining--;
                try {
                    long pos = posKey(c.localX(), c.localZ());
                    String hash = NbtHash.semanticHash(NbtReader.readRoot(c.nbt()));
                    if (before.put(pos, hash) != null) {
                        errors++;
                        details.add(inFile.getFileName() + " duplicate chunk slot " + c.localX() + "," + c.localZ());
                    }
                    raw.add(new RawChunk(c.localX(), c.localZ(), c.timestamp(), c.nbt()));
                } catch (RuntimeException e) {
                    errors++;
                    if (details.size() < 40) {
                        details.add(inFile.getFileName() + " chunk[" + c.localX() + "," + c.localZ() + "]: parse error: " + e);
                    }
                }
            }
            if (raw.isEmpty()) {
                continue;
            }
            inBytes += Files.size(inFile);
            Path outFile = outDir.resolve(inFile.getFileName());
            RegionFileWriter.write(outFile, rx, rz, raw);
            outBytes += Files.size(outFile);

            RegionFileReader.Result re = RegionFileReader.read(outFile, rx, rz);
            for (String err : re.errors()) {
                errors++;
                if (details.size() < 40) {
                    details.add(inFile.getFileName() + ": re-read error: " + err);
                }
            }
            Map<Long, String> after = new LinkedHashMap<>();
            for (RegionChunk c : re.chunks()) {
                try {
                    after.put(posKey(c.localX(), c.localZ()), NbtHash.semanticHash(NbtReader.readRoot(c.nbt())));
                } catch (RuntimeException e) {
                    errors++;
                    if (details.size() < 40) {
                        details.add(inFile.getFileName() + " chunk[" + c.localX() + "," + c.localZ() + "]: re-parse error: " + e);
                    }
                }
            }
            for (Map.Entry<Long, String> e : before.entrySet()) {
                String got = after.get(e.getKey());
                if (got == null) {
                    missing++;
                    if (details.size() < 40) {
                        details.add(inFile.getFileName() + " missing chunk at slot " + e.getKey());
                    }
                } else if (!got.equals(e.getValue())) {
                    mismatches++;
                    if (details.size() < 40) {
                        details.add(inFile.getFileName() + " hash mismatch at slot " + e.getKey());
                    }
                }
            }
            for (Long pos : after.keySet()) {
                if (!before.containsKey(pos)) {
                    extra++;
                    if (details.size() < 40) {
                        details.add(inFile.getFileName() + " unexpected chunk at slot " + pos);
                    }
                }
            }
            chunkCount += raw.size();
            fileCount++;
        }
        return new Result(fileCount, chunkCount, mismatches, missing, extra, errors, inBytes, outBytes, details);
    }

    private static long posKey(int lx, int lz) {
        return ((long) lz << 32) | (lx & 0xFFFFFFFFL);
    }
}
