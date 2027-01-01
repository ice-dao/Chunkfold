package dev.chunkfold.core.sem;

import dev.chunkfold.core.nbt.NbtHash;
import dev.chunkfold.core.nbt.NbtReader;
import dev.chunkfold.core.nbt.Tag;
import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Content hashing of chunk NBT for terrain diffing.
 *
 * The hash covers only world state that the generator reproduces and that
 * reflects real edits: sections (block states + biomes, without light arrays),
 * block entities, structures, carving masks and below-zero retrogen data.
 * Volatile bookkeeping (LastUpdate, InhabitedTime, Status, isLightOn,
 * Heightmaps, blending data, DataVersion, coordinates, scheduled ticks,
 * post-processing queues, entity lists) is ignored so a freshly generated chunk
 * and an untouched stored chunk hash equal regardless of save timing.
 */
public final class ChunkContent {
    /**
     * Root keys that describe persistent world state produced by the generator:
     * blocks and biomes, block entities, structure data and carving masks.
     * Transient bookkeeping (ticks, post-processing queues, entity lists, light,
     * heightmaps, timestamps, status) is intentionally excluded: it changes with
     * save timing and must not turn a pure generator chunk into a mismatch.
     */
    public static final List<String> CONTENT_KEYS = List.of(
            "sections", "block_entities", "structures", "CarvingMasks", "below_zero_retrogen");

    private ChunkContent() {
    }

    public static String hash(byte[] raw) {
        CompoundTag root = NbtReader.readRoot(raw);
        return hash(root);
    }

    public static String hash(CompoundTag root) {
        CompoundTag projection = new CompoundTag();
        for (String key : CONTENT_KEYS) {
            Tag t = root.get(key);
            if (t == null) {
                continue;
            }
            if (key.equals("sections") && t instanceof ListTag list) {
                projection.put(key, stripSections(list));
            } else {
                projection.put(key, t);
            }
        }
        return NbtHash.semanticHash(projection);
    }

    private static ListTag stripSections(ListTag sections) {
        ListTag out = new ListTag(sections.elementType());
        for (Tag item : sections.items()) {
            if (item instanceof CompoundTag sec) {
                CompoundTag copy = new CompoundTag();
                for (var e : sec.entries().entrySet()) {
                    String k = e.getKey();
                    if (k.equals("SkyLight") || k.equals("BlockLight")) {
                        continue;
                    }
                    copy.put(k, e.getValue());
                }
                out.add(copy);
            } else {
                out.add(item);
            }
        }
        return out;
    }

    /** Returns the Status string of a chunk root, or "" when absent. */
    public static String status(byte[] raw) {
        CompoundTag root = NbtReader.readRoot(raw);
        return root.getString("Status", "");
    }

    public static List<String> keysForInfo() {
        return new ArrayList<>(Collections.unmodifiableList(CONTENT_KEYS));
    }
}
