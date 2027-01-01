package dev.chunkfold.core.world;

import dev.chunkfold.core.anvil.RawChunk;
import dev.chunkfold.core.anvil.RegionFileWriter;
import dev.chunkfold.core.anvil.RegionFiles;
import dev.chunkfold.core.store.ChunkStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Writes a converted world back out as a complete vanilla world folder: every
 * non-storage entry is copied as-is, chunk storage is reconstructed from the
 * store into region/entities/poi files. The source world is never modified and
 * the target must not exist yet. Output is left in vanilla-readable Anvil form.
 */
public final class WorldExporter {
    public record Result(long chunks, long regions, long rawBytes, long copiedFiles, long elapsedMs, Path targetDir) {
    }

    private WorldExporter() {
    }

    public static Result export(Path worldDir, Path targetDir, Consumer<String> log) throws IOException {
        Path root = worldDir.toAbsolutePath().normalize();
        Path target = targetDir.toAbsolutePath().normalize();
        Path storeDir = root.resolve(WorldLayout.STORE_DIR_NAME);
        if (!Files.isRegularFile(storeDir.resolve("manifest.cfold"))) {
            throw new IOException("world is not converted (no chunkfold store): " + root);
        }
        if (target.startsWith(root) || root.startsWith(target)) {
            throw new IOException("export target must be outside the world directory: " + target);
        }
        if (Files.exists(target)) {
            throw new IOException("export target already exists: " + target);
        }
        long t0 = System.currentTimeMillis();
        Files.createDirectories(target);
        try {
            return doExport(root, target, storeDir, t0, log);
        } catch (IOException | RuntimeException e) {
            WorldConverter.deleteTree(target);
            throw e;
        }
    }

    private static Result doExport(Path root, Path target, Path storeDir, long t0, Consumer<String> log) throws IOException {
        long copied = 0;
        List<Path> entries;
        try (Stream<Path> walk = Files.walk(root)) {
            entries = walk.sorted().toList();
        }
        for (Path p : entries) {
            String rel = root.relativize(p).toString().replace('\\', '/');
            if (rel.isEmpty() || rel.equals(WorldLayout.STORE_DIR_NAME) || rel.startsWith(WorldLayout.STORE_DIR_NAME + "/")
                    || WorldLayout.isStorageRelPath(rel) || rel.equals("session.lock")) {
                continue;
            }
            Path dst = target.resolve(rel);
            if (Files.isDirectory(p)) {
                Files.createDirectories(dst);
            } else if (Files.isRegularFile(p)) {
                if (dst.getParent() != null) {
                    Files.createDirectories(dst.getParent());
                }
                Files.copy(p, dst, StandardCopyOption.COPY_ATTRIBUTES);
                copied++;
            }
        }

        long chunks = 0;
        long regions = 0;
        long rawBytes = 0;
        try (ChunkStore store = ChunkStore.open(storeDir)) {
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (String key : store.keys()) {
                WorldLayout.ParsedKey pk = WorldLayout.parseKey(key);
                if (pk == null) {
                    continue;
                }
                int rx = Math.floorDiv(pk.x(), 32);
                int rz = Math.floorDiv(pk.z(), 32);
                String group = pk.dim() + "|" + pk.kind() + "|" + rx + "|" + rz;
                groups.computeIfAbsent(group, k -> new ArrayList<>()).add(key);
            }
            for (Map.Entry<String, List<String>> e : groups.entrySet()) {
                String[] parts = e.getKey().split("\\|", 4);
                String dim = parts[0];
                String kind = parts[1];
                int rx = Integer.parseInt(parts[2]);
                int rz = Integer.parseInt(parts[3]);
                List<RawChunk> list = new ArrayList<>(e.getValue().size());
                for (String key : e.getValue()) {
                    WorldLayout.ParsedKey pk = WorldLayout.parseKey(key);
                    if (pk == null) {
                        continue;
                    }
                    ChunkStore.Location loc = store.meta(key);
                    byte[] nbt = store.get(key);
                    if (nbt == null) {
                        continue;
                    }
                    list.add(new RawChunk(Math.floorMod(pk.x(), 32), Math.floorMod(pk.z(), 32), (int) loc.timestamp(), nbt));
                    rawBytes += nbt.length;
                }
                Path dir = WorldLayout.dimDir(target, dim).resolve(kind);
                RegionFileWriter.write(dir.resolve(RegionFiles.fileName(rx, rz)), rx, rz, list);
                chunks += list.size();
                regions++;
            }
        }
        Result result = new Result(chunks, regions, rawBytes, copied, System.currentTimeMillis() - t0, target);
        if (log != null) {
            log.accept("exported chunks=" + chunks + " regions=" + regions + " copiedFiles=" + copied
                    + " raw=" + rawBytes + " elapsedMs=" + result.elapsedMs());
        }
        return result;
    }
}
