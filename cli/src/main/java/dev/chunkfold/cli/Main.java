package dev.chunkfold.cli;

import dev.chunkfold.core.rt.RoundTrip;
import dev.chunkfold.core.scan.ReportWriter;
import dev.chunkfold.core.scan.WorldScanner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.stream.Stream;

public final class Main {

    public static void main(String[] args) {
        try {
            if (args.length == 0) {
                usage();
                System.exit(2);
            }
            switch (args[0]) {
                case "scan" -> scan(args);
                case "roundtrip" -> roundtrip(args);
                case "pack" -> StoreCli.pack(args);
                case "unpack" -> StoreCli.unpack(args);
                case "verify" -> StoreCli.verify(args);
                case "stats" -> StoreCli.stats(args);
                case "doctor" -> StoreCli.doctor(args);
                case "compact" -> StoreCli.compact(args);
                case "train-dict" -> StoreCli.trainDict(args);
                case "diff-status" -> StoreCli.diffStatus(args);
                case "bench" -> StoreCli.bench(args);
                case "compare" -> StoreCli.compareCmd(args);
                case "world-convert" -> StoreCli.worldConvert(args);
                case "world-export" -> StoreCli.worldExport(args);
                case "-h", "--help", "help" -> usage();
                default -> {
                    System.err.println("unknown command: " + args[0]);
                    usage();
                    System.exit(2);
                }
            }
        } catch (Exception e) {
            System.err.println("error: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void usage() {
        System.out.println("""
                chunkfold tools
                usage:
                  chunkfold scan <worldDir> [--out report.md] [--json stats.json] [--limit N] [--only <fileRegex>]
                  chunkfold roundtrip <regionDir> [--out dir] [--limit N] [--only <fileRegex>] [--keep]

                store (P1):
                  chunkfold pack <regionDir> <storeDir> [--dim overworld] [--kind region] [--codec zstd|zlib|raw]
                               [--level N] [--pack-size MB] [--only <fileRegex>] [--limit N]
                               [--flags dedup,light,heightmaps]
                               [--no-dict] [--dict-size KB] [--dict-budget MB] [--dict-samples N] [--dict-min-raw MB]
                  chunkfold unpack <storeDir> <outRegionDir> [--dim overworld] [--kind region] [--verify-against <regionDir>]
                  chunkfold verify <storeDir>
                  chunkfold stats <storeDir>
                  chunkfold doctor <storeDir> [--repair <newStoreDir>]
                  chunkfold compact <storeDir> [--level N]
                  chunkfold train-dict <storeDir> [--size KB] [--budget MB] [--samples N]
                  chunkfold diff-status <worldDir> [--extra <platformExtra>]
                  chunkfold bench <regionDir> [--limit N] [--only <fileRegex>]
                  chunkfold compare <regionDirA> <regionDirB> [--strip dedup|light|heightmaps|all|<bitmask>]
                  chunkfold world-convert <worldDir> [--flags dedup,light,heightmaps]
                               [--no-dict] [--dict-size KB] [--dict-budget MB] [--dict-samples N] [--dict-min-raw MB]
                  chunkfold world-export <worldDir> <targetWorldDir>

                semantic flags (--flags): dedup, light, heightmaps, all, or bitmask (1=dedup 2=strip light 4=strip heightmaps)
                dictionary: trained automatically on import (pack / world-convert) unless --no-dict;
                            skipped below --dict-min-raw (default 8 MB live raw)
                """);
    }

    private static void scan(String[] args) throws Exception {
        Path world = null;
        Path out = null;
        Path json = null;
        int limit = 0;
        String only = null;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> out = Path.of(args[++i]);
                case "--json" -> json = Path.of(args[++i]);
                case "--limit" -> limit = Integer.parseInt(args[++i]);
                case "--only" -> only = args[++i];
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    world = Path.of(args[i]);
                }
            }
        }
        if (world == null) {
            throw new IllegalArgumentException("scan requires <worldDir>");
        }
        long t0 = System.currentTimeMillis();
        WorldScanner.Stats st = WorldScanner.scan(world, new WorldScanner.Options(limit, only));
        long elapsed = System.currentTimeMillis() - t0;
        String md = ReportWriter.toMarkdown(st, System.currentTimeMillis());
        if (out != null) {
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.writeString(out, md, StandardCharsets.UTF_8);
        } else {
            System.out.println(md);
        }
        if (json != null) {
            if (json.getParent() != null) {
                Files.createDirectories(json.getParent());
            }
            Files.writeString(json, ReportWriter.toJson(st), StandardCharsets.UTF_8);
        }
        System.out.println("scan summary: chunks=" + st.chunks
                + ", rawNbt=" + mb(st.rawBytes)
                + ", errors=" + st.errors
                + ", folders=" + st.folders.size()
                + ", took=" + elapsed + " ms");
        if (out != null) {
            System.out.println("report: " + out.toAbsolutePath());
        }
        if (json != null) {
            System.out.println("json:   " + json.toAbsolutePath());
        }
    }

    private static void roundtrip(String[] args) throws Exception {
        Path inDir = null;
        Path outDir = null;
        boolean outGiven = false;
        boolean keep = false;
        int limit = 0;
        String only = null;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> {
                    outDir = Path.of(args[++i]);
                    outGiven = true;
                }
                case "--limit" -> limit = Integer.parseInt(args[++i]);
                case "--only" -> only = args[++i];
                case "--keep" -> keep = true;
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("unknown option " + args[i]);
                    }
                    inDir = Path.of(args[i]);
                }
            }
        }
        if (inDir == null) {
            throw new IllegalArgumentException("roundtrip requires <regionDir>");
        }
        boolean temp = outDir == null;
        if (temp) {
            outDir = Files.createTempDirectory("chunkfold-roundtrip-");
        }
        long t0 = System.currentTimeMillis();
        RoundTrip.Result r = RoundTrip.run(inDir, outDir, limit, only);
        long elapsed = System.currentTimeMillis() - t0;
        System.out.println("roundtrip: files=" + r.files() + ", chunks=" + r.chunks()
                + ", mismatches=" + r.mismatches() + ", missing=" + r.missing()
                + ", extra=" + r.extra() + ", errors=" + r.errors()
                + ", in=" + mb(r.inBytes()) + ", out=" + mb(r.outBytes())
                + ", took=" + elapsed + " ms"
                + ", outDir=" + (outGiven || keep ? outDir.toAbsolutePath() : "(temp, removed)"));
        for (String d : r.details()) {
            System.out.println("  ! " + d);
        }
        System.out.println(r.ok() ? "RESULT: PASS" : "RESULT: FAIL");
        if (temp && !keep) {
            deleteQuietly(outDir);
        }
        if (!r.ok()) {
            System.exit(1);
        }
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f MB", bytes / 1048576.0);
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
