package dev.chunkfold.core.world;

import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.ChunkStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Fingerprint of everything that decides chunk generation: version, world gen
 * settings (seed, dimensions, generator settings, feature flags), data packs and
 * the platform's mod list (passed in as an opaque extra string by the loader).
 * Terrain diffing is only valid while this fingerprint is unchanged.
 */
public final class GenFingerprint {
    private GenFingerprint() {
    }

    public record Result(String sha256, Map<String, String> parts) {
    }

    public record Check(boolean match, String stored, String current, Result detail) {
    }

    public static CompoundTag readLevelDat(Path worldDir) throws IOException {
        Path file = worldDir.resolve("level.dat");
        if (!Files.isRegularFile(file)) {
            throw new IOException("level.dat not found in " + worldDir);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            byte[] data = in.readAllBytes();
            return NbtReader.readRoot(data);
        } catch (RuntimeException e) {
            throw new IOException("cannot parse level.dat: " + e.getMessage(), e);
        }
    }

    public static Result compute(Path worldDir, String platformExtra) throws IOException {
        Path root = worldDir.toAbsolutePath().normalize();
        CompoundTag level = readLevelDat(root);
        CompoundTag data = level.getCompound("Data");
        if (data == null) {
            throw new IOException("level.dat has no Data compound");
        }
        Map<String, String> parts = new TreeMap<>();
        parts.put("dataVersion", String.valueOf(data.getInt("DataVersion", -1)));
        parts.put("version", hashOf(data.get("Version")));
        parts.put("worldGenSettings", hashOf(data.get("WorldGenSettings")));
        parts.put("dataPacks", hashOf(data.get("DataPacks")));
        parts.put("enabledFeatures", hashOf(data.get("enabled_features")));
        parts.put("datapackFiles", datapackFilesHash(root));
        parts.put("platform", ChunkSem.sha256Hex((platformExtra == null ? "" : platformExtra).getBytes(StandardCharsets.UTF_8)));

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : parts.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        String sha = ChunkSem.sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
        return new Result(sha, Collections.unmodifiableMap(new LinkedHashMap<>(parts)));
    }

    private static String hashOf(Tag tag) {
        if (tag == null) {
            return "absent";
        }
        return ChunkSem.sha256Hex(NbtHash.canonicalBytes(tag));
    }

    /** Hashes every file under worldDir/datapacks (relative path, size, content hash). Absent dir -> "none". */
    private static String datapackFilesHash(Path worldDir) throws IOException {
        Path dir = worldDir.resolve("datapacks");
        if (!Files.isDirectory(dir)) {
            return "none";
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(dir)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }
        StringBuilder sb = new StringBuilder();
        for (Path p : files) {
            String rel = dir.relativize(p).toString().replace('\\', '/');
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            try (InputStream in = Files.newInputStream(p)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            sb.append(rel).append(':').append(Files.size(p)).append(':').append(NbtHash.hex(md.digest())).append('\n');
        }
        return ChunkSem.sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Compares the store's recorded fingerprint with the current world state. */
    public static Check check(ChunkStore store, Path worldDir, String platformExtra) throws IOException {
        Result current = compute(worldDir, platformExtra);
        String stored = store.genFingerprint();
        return new Check(stored.equals(current.sha256()), stored, current.sha256(), current);
    }
}
