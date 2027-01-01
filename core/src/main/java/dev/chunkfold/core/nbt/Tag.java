package dev.chunkfold.core.nbt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * NBT tag model. Owned by chunkfold core so that parsing, canonical encoding and
 * hashing do not depend on any Minecraft or loader classes.
 */
public sealed interface Tag
        permits Tag.ByteTag, Tag.ShortTag, Tag.IntTag, Tag.LongTag, Tag.FloatTag, Tag.DoubleTag,
                Tag.ByteArrayTag, Tag.StringTag, Tag.ListTag, Tag.CompoundTag, Tag.IntArrayTag, Tag.LongArrayTag {

    byte END = 0;
    byte BYTE = 1;
    byte SHORT = 2;
    byte INT = 3;
    byte LONG = 4;
    byte FLOAT = 5;
    byte DOUBLE = 6;
    byte BYTE_ARRAY = 7;
    byte STRING = 8;
    byte LIST = 9;
    byte COMPOUND = 10;
    byte INT_ARRAY = 11;
    byte LONG_ARRAY = 12;

    byte typeId();

    record ByteTag(byte value) implements Tag {
        @Override public byte typeId() { return BYTE; }
    }

    record ShortTag(short value) implements Tag {
        @Override public byte typeId() { return SHORT; }
    }

    record IntTag(int value) implements Tag {
        @Override public byte typeId() { return INT; }
    }

    record LongTag(long value) implements Tag {
        @Override public byte typeId() { return LONG; }
    }

    record FloatTag(float value) implements Tag {
        @Override public byte typeId() { return FLOAT; }
    }

    record DoubleTag(double value) implements Tag {
        @Override public byte typeId() { return DOUBLE; }
    }

    record ByteArrayTag(byte[] value) implements Tag {
        @Override public byte typeId() { return BYTE_ARRAY; }
    }

    record StringTag(String value) implements Tag {
        @Override public byte typeId() { return STRING; }
    }

    record IntArrayTag(int[] value) implements Tag {
        @Override public byte typeId() { return INT_ARRAY; }
    }

    record LongArrayTag(long[] value) implements Tag {
        @Override public byte typeId() { return LONG_ARRAY; }
    }

    final class ListTag implements Tag {
        private final byte elementType;
        private final ArrayList<Tag> items = new ArrayList<>();

        public ListTag(byte elementType) {
            this.elementType = elementType;
        }

        @Override public byte typeId() { return LIST; }

        public byte elementType() { return elementType; }

        public List<Tag> items() { return items; }

        public int size() { return items.size(); }

        public Tag get(int index) { return items.get(index); }

        public ListTag set(int index, Tag tag) {
            if (tag.typeId() != elementType) {
                throw new IllegalArgumentException("List element type " + elementType + " does not match tag type " + tag.typeId());
            }
            items.set(index, tag);
            return this;
        }

        public ListTag add(Tag tag) {
            if (tag.typeId() != elementType) {
                throw new IllegalArgumentException("List element type " + elementType + " does not match tag type " + tag.typeId());
            }
            items.add(tag);
            return this;
        }

        public boolean isEmpty() { return items.isEmpty(); }
    }

    final class CompoundTag implements Tag {
        private final LinkedHashMap<String, Tag> entries = new LinkedHashMap<>();

        @Override public byte typeId() { return COMPOUND; }

        public Map<String, Tag> entries() { return entries; }

        public int size() { return entries.size(); }

        public boolean contains(String key) { return entries.containsKey(key); }

        public Tag get(String key) { return entries.get(key); }

        public CompoundTag put(String key, Tag value) {
            entries.put(key, value);
            return this;
        }

        public Tag remove(String key) {
            return entries.remove(key);
        }

        public CompoundTag putByte(String key, int value) { return put(key, new ByteTag((byte) value)); }

        public CompoundTag putShort(String key, int value) { return put(key, new ShortTag((short) value)); }

        public CompoundTag putInt(String key, int value) { return put(key, new IntTag(value)); }

        public CompoundTag putLong(String key, long value) { return put(key, new LongTag(value)); }

        public CompoundTag putFloat(String key, float value) { return put(key, new FloatTag(value)); }

        public CompoundTag putDouble(String key, double value) { return put(key, new DoubleTag(value)); }

        public CompoundTag putString(String key, String value) { return put(key, new StringTag(value)); }

        public CompoundTag putBoolean(String key, boolean value) { return put(key, new ByteTag((byte) (value ? 1 : 0))); }

        public String getString(String key, String fallback) {
            Tag tag = entries.get(key);
            return tag instanceof StringTag s ? s.value() : fallback;
        }

        public int getInt(String key, int fallback) {
            Tag tag = entries.get(key);
            return tag instanceof IntTag i ? i.value() : fallback;
        }

        public long getLong(String key, long fallback) {
            Tag tag = entries.get(key);
            return tag instanceof LongTag l ? l.value() : fallback;
        }

        public byte getByte(String key, byte fallback) {
            Tag tag = entries.get(key);
            return tag instanceof ByteTag b ? b.value() : fallback;
        }

        public ListTag getList(String key) {
            Tag tag = entries.get(key);
            return tag instanceof ListTag l ? l : null;
        }

        public CompoundTag getCompound(String key) {
            Tag tag = entries.get(key);
            return tag instanceof CompoundTag c ? c : null;
        }
    }
}
