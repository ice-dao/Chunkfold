package dev.chunkfold.core.sem;

import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.NbtWriter;
import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.IntTag;
import dev.chunkfold.core.nbt.Tag.ListTag;
import dev.chunkfold.core.nbt.Tag.StringTag;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Semantic chunk normalization shared by the store and the offline tools.
 *
 * Flags (bitmask, persisted in the store manifest):
 *   1  DEDUP_SECTIONS   replace 16x16x16 section compounds with content hashes,
 *                       identical sections are stored once under {@code #sec/<hash>}
 *   2  STRIP_LIGHT      drop SkyLight/BlockLight arrays and set isLightOn=0
 *                       (the game relights the chunk on load)
 *   4  STRIP_HEIGHTMAPS drop Heightmaps (ChunkSerializer primes missing maps on load)
 *   8  DIFF_TERRAIN     terrain diffing enabled: chunks equal to generator output are
 *                       replaced by a regen marker (see ChunkStore / ChunkContent); never
 *                       changes payload normalization (ALL excludes it)
 *
 * DEDUP alone is lossless. STRIP flags are semantics preserving for the game but
 * remove derived data; comparisons against stripped sources must pass the same
 * strip mask to {@link #semanticHash(byte[], int)}.
 */
public final class ChunkSem {
    public static final int DEDUP_SECTIONS = 1;
    public static final int STRIP_LIGHT = 2;
    public static final int STRIP_HEIGHTMAPS = 4;
    public static final int DIFF_TERRAIN = 8;
    public static final int ALL = DEDUP_SECTIONS | STRIP_LIGHT | STRIP_HEIGHTMAPS;
    public static final int STRIP_MASK = STRIP_LIGHT | STRIP_HEIGHTMAPS;

    public static final String REF_KEY = "=ref";
    public static final String MARKER_KEY = "=chunkfold";
    public static final String BLOB_PREFIX = "#sec/";
    /** Sections smaller than this stay inline; the extra blob frame would not pay for itself. */
    public static final int MIN_BLOB_BYTES = 1024;

    private ChunkSem() {
    }

    public record Blob(String hash, byte[] bytes) {
    }

    public record Norm(byte[] main, List<Blob> blobs, int flags) {
    }

    @FunctionalInterface
    public interface BlobLookup {
        byte[] fetch(String hash) throws IOException;
    }

    public static String flagsName(int flags) {
        if (flags == 0) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        if ((flags & DEDUP_SECTIONS) != 0) {
            sb.append("dedup");
        }
        if ((flags & STRIP_LIGHT) != 0) {
            sb.append(sb.length() > 0 ? "+" : "").append("stripLight");
        }
        if ((flags & STRIP_HEIGHTMAPS) != 0) {
            sb.append(sb.length() > 0 ? "+" : "").append("stripHeightmaps");
        }
        if ((flags & DIFF_TERRAIN) != 0) {
            sb.append(sb.length() > 0 ? "+" : "").append("terrainDiff");
        }
        return sb.toString();
    }

    public static int parseFlags(String text) {
        if (text == null || text.isEmpty() || text.equalsIgnoreCase("none")) {
            return 0;
        }
        if (text.chars().allMatch(Character::isDigit)) {
            return Integer.parseInt(text);
        }
        int flags = 0;
        for (String part : text.split("[+,]")) {
            switch (part.trim().toLowerCase()) {
                case "dedup" -> flags |= DEDUP_SECTIONS;
                case "light", "striplight" -> flags |= STRIP_LIGHT;
                case "heightmaps", "stripheightmaps" -> flags |= STRIP_HEIGHTMAPS;
                case "all" -> flags |= ALL;
                case "diff", "terraindiff" -> flags |= DIFF_TERRAIN;
                default -> throw new IllegalArgumentException("unknown semantic flag: " + part);
            }
        }
        return flags;
    }

    public static String sha256Hex(byte[] data) {
        try {
            return NbtHash.hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Normalizes one chunk record. Returns null when the record is not a chunk
     * compound (entities/poi records etc.) or no flag is set; callers then store
     * the payload untouched.
     */
    public static Norm normalize(byte[] raw, int flags) {
        if ((flags & ALL) == 0) {
            return null;
        }
        CompoundTag root;
        try {
            root = NbtReader.readRoot(raw);
        } catch (RuntimeException e) {
            return null;
        }
        return normalize(root, flags);
    }

    public static Norm normalize(CompoundTag root, int flags) {
        ListTag sections = root.getList("sections");
        if (sections == null || !root.contains("DataVersion") || !root.contains("xPos") || !root.contains("zPos")) {
            return null;
        }
        int applied = flags & ALL;
        if (applied == 0) {
            return null;
        }
        List<Blob> blobs = new ArrayList<>();
        if ((applied & STRIP_LIGHT) != 0) {
            if (root.contains("isLightOn")) {
                root.putByte("isLightOn", 0);
            }
        }
        if ((applied & STRIP_HEIGHTMAPS) != 0) {
            root.remove("Heightmaps");
        }
        for (int i = 0; i < sections.size(); i++) {
            if (!(sections.get(i) instanceof CompoundTag sec)) {
                continue;
            }
            if ((applied & STRIP_LIGHT) != 0) {
                sec.remove("SkyLight");
                sec.remove("BlockLight");
            }
            if ((applied & DEDUP_SECTIONS) != 0) {
                byte[] canonical = NbtHash.canonicalBytes(sec);
                if (canonical.length >= MIN_BLOB_BYTES) {
                    String hash = sha256Hex(canonical);
                    byte[] blob = NbtWriter.writeRoot(sec);
                    blobs.add(new Blob(hash, blob));
                    CompoundTag stub = new CompoundTag();
                    stub.put(REF_KEY, new StringTag(hash));
                    if (sec.contains("Y")) {
                        stub.put("Y", sec.get("Y"));
                    }
                    sections.set(i, stub);
                }
            }
        }
        root.put(MARKER_KEY, new IntTag(applied));
        return new Norm(NbtWriter.writeRoot(root), blobs, applied);
    }

    /** Expands a stored payload back into a plain chunk NBT. Payloads without a marker pass through. */
    public static byte[] restore(byte[] payload, BlobLookup lookup) throws IOException {
        CompoundTag root;
        try {
            root = NbtReader.readRoot(payload);
        } catch (RuntimeException e) {
            return payload;
        }
        if (!(root.get(MARKER_KEY) instanceof IntTag)) {
            return payload;
        }
        ListTag sections = root.getList("sections");
        if (sections != null) {
            for (int i = 0; i < sections.size(); i++) {
                if (!(sections.get(i) instanceof CompoundTag sec)) {
                    continue;
                }
                if (sec.get(REF_KEY) instanceof StringTag ref) {
                    byte[] blob = lookup.fetch(ref.value());
                    if (blob == null) {
                        throw new IOException("missing section blob " + ref.value());
                    }
                    CompoundTag real;
                    try {
                        real = NbtReader.readRoot(blob);
                    } catch (RuntimeException e) {
                        throw new IOException("corrupt section blob " + ref.value(), e);
                    }
                    sections.set(i, real);
                }
            }
        }
        root.remove(MARKER_KEY);
        return NbtWriter.writeRoot(root);
    }

    /** Collects the blob hashes referenced by a normalized payload (used by compaction GC). */
    public static List<String> collectRefs(byte[] payload) {
        CompoundTag root;
        try {
            root = NbtReader.readRoot(payload);
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        ListTag sections = root.getList("sections");
        if (sections == null) {
            return Collections.emptyList();
        }
        List<String> refs = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            if (sections.get(i) instanceof CompoundTag sec && sec.get(REF_KEY) instanceof StringTag ref) {
                refs.add(ref.value());
            }
        }
        return refs;
    }

    /** Semantic hash with optional stripping so stripped stores can be compared against originals. */
    public static String semanticHash(byte[] raw, int stripFlags) {
        CompoundTag root = NbtReader.readRoot(raw);
        return semanticHash(root, stripFlags);
    }

    public static String semanticHash(CompoundTag root, int stripFlags) {
        int mask = stripFlags & STRIP_MASK;
        if (mask == 0) {
            return NbtHash.semanticHash(root);
        }
        ListTag sections = root.getList("sections");
        if (sections == null || !root.contains("DataVersion")) {
            return NbtHash.semanticHash(root);
        }
        if ((mask & STRIP_HEIGHTMAPS) != 0) {
            root.remove("Heightmaps");
        }
        if ((mask & STRIP_LIGHT) != 0) {
            root.remove(MARKER_KEY);
            if (root.contains("isLightOn")) {
                root.putByte("isLightOn", 0);
            }
            for (int i = 0; i < sections.size(); i++) {
                if (sections.get(i) instanceof CompoundTag sec) {
                    sec.remove("SkyLight");
                    sec.remove("BlockLight");
                }
            }
        }
        root.remove(MARKER_KEY);
        return NbtHash.semanticHash(root);
    }

    /** Walks a normalized chunk and returns the number of section blobs it references. */
    public static int countRefs(byte[] payload) {
        return collectRefs(payload).size();
    }
}