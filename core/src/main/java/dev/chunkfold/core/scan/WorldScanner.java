package dev.chunkfold.core.scan;

import dev.chunkfold.core.anvil.RegionChunk;
import dev.chunkfold.core.anvil.RegionFileReader;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Field inventory scanner for a vanilla world folder. It answers the P0
 * questions with real numbers: how many chunks, how many raw bytes, which NBT
 * keys carry the bytes, and how much sits in folders that are not chunk data.
 */
public final class WorldScanner {
    /** fieldDepth = 3 reaches sections[].block_states.data and block_entities[].item.id. */
    public static final int FIELD_DEPTH = 3;

    public record Options(int limitChunks, String onlyRegex) {
        public static Options defaults() {
            return new Options(0, null);
        }
    }

    public static final class FolderStats {
        public String dim;
        public String kind;
        public Path dir;
        public long files;
        public long fileBytes;
        public long chunks;
        public long rawBytes;
        public long errors;
        public final Map<String, Long> compressionHist = new TreeMap<>();
    }

    public static final class Stats {
        public Path worldDir;
        public String versionName;
        public Integer dataVersion;
        public long chunks;
        public long rawBytes;
        public long errors;
        public long sections;
        public long chunksWithLight;
        public long chunksWithBlockEntities;
        public long chunksWithEntities;
        public long blockEntityCount;
        public long entityCount;
        public final List<FolderStats> folders = new ArrayList<>();
        /** path -> {rawBytes, occurrences, chunkHits} */
        public final Map<String, long[]> fields = new LinkedHashMap<>();
        public final Map<String, Long> statusHist = new TreeMap<>();
        public final Map<String, Long> dataVersions = new TreeMap<>();
        public final Map<String, Long> blockEntityIds = new TreeMap<>();
        public final Map<String, Long> entityIds = new TreeMap<>();
        /** top-level world entries -> size in bytes (-1 when unreadable) */
        public final Map<String, Long> topLevelSizes = new LinkedHashMap<>();
        public final Set<String> scannedTopLevel = new HashSet<>();
        public final List<String> errorSamples = new ArrayList<>();
    }

    private WorldScanner() {
    }

    public static Stats scan(Path worldDir, Options options) throws IOException {
        Path world = worldDir.toAbsolutePath().normalize();
        Stats st = new Stats();
        st.worldDir = world;
        readLevelDat(world, st);

        List<FolderStats> folders = discoverFolders(world);
        long[] forChunks = {options.limitChunks() <= 0 ? Long.MAX_VALUE : options.limitChunks()};
        Pattern only = options.onlyRegex() == null || options.onlyRegex().isBlank() ? null : Pattern.compile(options.onlyRegex());

        for (FolderStats f : folders) {
            if (!Files.isDirectory(f.dir)) {
                continue;
            }
            st.folders.add(f);
            try {
                Path rel = world.relativize(f.dir);
                if (rel.getNameCount() > 0) {
                    st.scannedTopLevel.add(rel.getName(0).toString());
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        for (FolderStats f : st.folders) {
            if (forChunks[0] <= 0) {
                break;
            }
            List<Path> files = listRegionFiles(f.dir, only);
            for (Path file : files) {
                if (forChunks[0] <= 0) {
                    break;
                }
                f.files++;
                long fileSize;
                try {
                    fileSize = Files.size(file);
                } catch (IOException e) {
                    fileSize = 0;
                }
                f.fileBytes += fileSize;

                int[] coords = RegionFiles.parseCoords(file);
                int rx = coords == null ? 0 : coords[0];
                int rz = coords == null ? 0 : coords[1];
                RegionFileReader.Result result = RegionFileReader.read(file, rx, rz);
                for (String err : result.errors()) {
                    f.errors++;
                    st.errors++;
                    if (st.errorSamples.size() < 30) {
                        st.errorSamples.add(file.getFileName() + ": " + err);
                    }
                }
                for (RegionChunk chunk : result.chunks()) {
                    if (forChunks[0] <= 0) {
                        break;
                    }
                    forChunks[0]--;
                    f.chunks++;
                    st.chunks++;
                    f.rawBytes += chunk.nbt().length;
                    st.rawBytes += chunk.nbt().length;
                    f.compressionHist.merge("scheme " + chunk.compressionType(), 1L, Long::sum);
                    try {
                        processChunk(st, chunk.nbt());
                    } catch (RuntimeException e) {
                        f.errors++;
                        st.errors++;
                        if (st.errorSamples.size() < 30) {
                            st.errorSamples.add(file.getFileName() + " chunk[" + chunk.localX() + "," + chunk.localZ() + "]: " + e);
                        }
                    }
                }
            }
        }

        try (DirectoryStream<Path> entries = Files.newDirectoryStream(world)) {
            List<Path> sorted = new ArrayList<>();
            for (Path p : entries) {
                sorted.add(p);
            }
            sorted.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path p : sorted) {
                st.topLevelSizes.put(p.getFileName().toString(), sizeOf(p));
            }
        } catch (IOException e) {
            // non-fatal: world folder may be restricted
        }
        return st;
    }

    private static List<Path> listRegionFiles(Path dir, Pattern only) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.mca")) {
            for (Path p : ds) {
                if (only != null && !only.matcher(p.getFileName().toString()).find()) {
                    continue;
                }
                files.add(p);
            }
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return files;
    }

    private static void processChunk(Stats st, byte[] nbt) {
        Tag.CompoundTag root = NbtReader.readRoot(nbt);
        Set<String> present = new HashSet<>();
        collect(root, "", FIELD_DEPTH, st.fields, present);
        for (String path : present) {
            long[] s = st.fields.get(path);
            if (s != null) {
                s[2]++;
            }
        }
        st.statusHist.merge(root.getString("Status", "?"), 1L, Long::sum);
        st.dataVersions.merge(String.valueOf(root.getInt("DataVersion", -1)), 1L, Long::sum);

        Tag.ListTag sections = root.getList("sections");
        boolean light = false;
        if (sections != null) {
            st.sections += sections.size();
            for (Tag t : sections.items()) {
                if (t instanceof Tag.CompoundTag sec && (nonEmptyArray(sec.get("BlockLight")) || nonEmptyArray(sec.get("SkyLight")))) {
                    light = true;
                }
            }
        }
        if (light) {
            st.chunksWithLight++;
        }

        Tag.ListTag blockEntities = root.getList("block_entities");
        if (blockEntities != null && blockEntities.size() > 0) {
            st.chunksWithBlockEntities++;
            st.blockEntityCount += blockEntities.size();
            for (Tag t : blockEntities.items()) {
                if (t instanceof Tag.CompoundTag be) {
                    st.blockEntityIds.merge(be.getString("id", "?"), 1L, Long::sum);
                }
            }
        }

        Tag.ListTag entities = root.getList("entities");
        if (entities != null && entities.size() > 0) {
            st.chunksWithEntities++;
            st.entityCount += entities.size();
            for (Tag t : entities.items()) {
                if (t instanceof Tag.CompoundTag en) {
                    st.entityIds.merge(en.getString("id", "?"), 1L, Long::sum);
                }
            }
        }
    }

    private static boolean nonEmptyArray(Tag tag) {
        if (tag instanceof Tag.ByteArrayTag a) {
            return a.value().length > 0;
        }
        if (tag instanceof Tag.LongArrayTag a) {
            return a.value().length > 0;
        }
        if (tag instanceof Tag.IntArrayTag a) {
            return a.value().length > 0;
        }
        return false;
    }

    private static void collect(Tag.CompoundTag comp, String prefix, int depth, Map<String, long[]> acc, Set<String> present) {
        for (Map.Entry<String, Tag> e : comp.entries().entrySet()) {
            String path = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            long size = 1L + 2L + NbtWriter.utfLength(e.getKey()) + NbtWriter.sizeOf(e.getValue());
            long[] s = acc.computeIfAbsent(path, k -> new long[3]);
            s[0] += size;
            s[1]++;
            present.add(path);
            if (depth > 0) {
                Tag value = e.getValue();
                if (value instanceof Tag.CompoundTag c) {
                    collect(c, path, depth - 1, acc, present);
                } else if (value instanceof Tag.ListTag l && l.elementType() == Tag.COMPOUND) {
                    for (Tag item : l.items()) {
                        if (item instanceof Tag.CompoundTag c) {
                            collect(c, path + "[]", depth - 1, acc, present);
                        }
                    }
                }
            }
        }
    }

    private static List<FolderStats> discoverFolders(Path world) {
        List<FolderStats> list = new ArrayList<>();
        addDim(list, "overworld", world);
        addDim(list, "nether", world.resolve("DIM-1"));
        addDim(list, "end", world.resolve("DIM1"));
        Path dims = world.resolve("dimensions");
        if (Files.isDirectory(dims)) {
            try (DirectoryStream<Path> namespaces = Files.newDirectoryStream(dims)) {
                for (Path ns : namespaces) {
                    if (!Files.isDirectory(ns)) {
                        continue;
                    }
                    try (DirectoryStream<Path> ids = Files.newDirectoryStream(ns)) {
                        for (Path id : ids) {
                            if (Files.isDirectory(id) && hasStorage(id)) {
                                addDim(list, "dim " + ns.getFileName() + "/" + id.getFileName(), id);
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return list;
    }

    private static boolean hasStorage(Path dimDir) {
        return Files.isDirectory(dimDir.resolve("region"))
                || Files.isDirectory(dimDir.resolve("entities"))
                || Files.isDirectory(dimDir.resolve("poi"));
    }

    private static void addDim(List<FolderStats> list, String dim, Path dimDir) {
        if (!hasStorage(dimDir)) {
            return;
        }
        for (String kind : new String[]{"region", "entities", "poi"}) {
            Path dir = dimDir.resolve(kind);
            if (Files.isDirectory(dir)) {
                FolderStats f = new FolderStats();
                f.dim = dim;
                f.kind = kind;
                f.dir = dir;
                list.add(f);
            }
        }
    }

    private static void readLevelDat(Path world, Stats st) {
        Path levelDat = world.resolve("level.dat");
        if (!Files.isRegularFile(levelDat)) {
            return;
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(levelDat))) {
            Tag.CompoundTag root = NbtReader.readRoot(in.readAllBytes());
            Tag.CompoundTag data = root.getCompound("Data");
            if (data != null) {
                Tag.CompoundTag version = data.getCompound("Version");
                if (version != null) {
                    st.versionName = version.getString("Name", null);
                }
                int dv = data.getInt("DataVersion", -1);
                if (dv >= 0) {
                    st.dataVersion = dv;
                }
            }
        } catch (Exception ignored) {
            // level.dat is informational for the report; scan proceeds without it
        }
    }

    private static long sizeOf(Path p) {
        try {
            if (Files.isRegularFile(p)) {
                return Files.size(p);
            }
            if (Files.isDirectory(p)) {
                try (Stream<Path> walk = Files.walk(p)) {
                    long sum = 0;
                    for (Path f : (Iterable<Path>) walk::iterator) {
                        if (Files.isRegularFile(f)) {
                            try {
                                sum += Files.size(f);
                            } catch (IOException ignored) {
                            }
                        }
                    }
                    return sum;
                }
            }
        } catch (IOException ignored) {
        }
        return -1;
    }
}
