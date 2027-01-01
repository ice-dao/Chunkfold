package dev.chunkfold.core.nbt;

import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;

import java.util.Arrays;

/**
 * Reader for the binary NBT format. Strings are decoded as modified UTF-8
 * (the same encoding as DataInput.readUTF), because vanilla writes them that way
 * and supplementary characters are stored as two 3-byte surrogate sequences.
 */
public final class NbtReader {
    public static final int MAX_DEPTH = 512;

    private final byte[] data;
    private int pos;
    private final int end;

    private NbtReader(byte[] data) {
        this.data = data;
        this.pos = 0;
        this.end = data.length;
    }

    public static CompoundTag readRoot(byte[] data) {
        if (data == null || data.length == 0) {
            throw new NbtFormatException("Empty NBT data");
        }
        NbtReader r = new NbtReader(data);
        int type = r.u8();
        if (type != Tag.COMPOUND) {
            throw new NbtFormatException("Root tag is not a compound: type " + type);
        }
        r.readString();
        CompoundTag root = (CompoundTag) r.readPayload(Tag.COMPOUND, 0);
        if (r.pos != r.end) {
            throw new NbtFormatException("Trailing bytes after root compound: " + (r.end - r.pos));
        }
        return root;
    }

    private int u8() {
        if (pos >= end) {
            throw new NbtFormatException("Unexpected end of NBT data");
        }
        return data[pos++] & 0xFF;
    }

    private int u16() {
        int a = u8();
        int b = u8();
        return (a << 8) | b;
    }

    private int i32() {
        int a = u16();
        int b = u16();
        return (a << 16) | b;
    }

    private long i64() {
        long a = i32() & 0xFFFFFFFFL;
        long b = i32() & 0xFFFFFFFFL;
        return (a << 32) | b;
    }

    private String readString() {
        int len = u16();
        if (pos + len > end) {
            throw new NbtFormatException("String of " + len + " bytes exceeds remaining buffer");
        }
        int stop = pos + len;
        char[] buf = new char[len];
        int n = 0;
        while (pos < stop) {
            int a = data[pos++] & 0xFF;
            if (a < 0x80) {
                buf[n++] = (char) a;
            } else if ((a & 0xE0) == 0xC0) {
                if (pos >= stop) {
                    throw new NbtFormatException("Truncated 2-byte sequence in string");
                }
                int b = data[pos++] & 0xFF;
                buf[n++] = (char) (((a & 0x1F) << 6) | (b & 0x3F));
            } else if ((a & 0xF0) == 0xE0) {
                if (pos + 1 >= stop) {
                    throw new NbtFormatException("Truncated 3-byte sequence in string");
                }
                int b = data[pos++] & 0xFF;
                int c = data[pos++] & 0xFF;
                buf[n++] = (char) (((a & 0x0F) << 12) | ((b & 0x3F) << 6) | (c & 0x3F));
            } else {
                throw new NbtFormatException("Invalid modified UTF-8 lead byte " + a);
            }
        }
        return new String(buf, 0, n);
    }

    private Tag readPayload(int type, int depth) {
        if (depth > MAX_DEPTH) {
            throw new NbtFormatException("NBT nesting exceeds " + MAX_DEPTH);
        }
        switch (type) {
            case Tag.BYTE:
                return new Tag.ByteTag((byte) u8());
            case Tag.SHORT:
                return new Tag.ShortTag((short) u16());
            case Tag.INT:
                return new Tag.IntTag(i32());
            case Tag.LONG:
                return new Tag.LongTag(i64());
            case Tag.FLOAT:
                return new Tag.FloatTag(Float.intBitsToFloat(i32()));
            case Tag.DOUBLE:
                return new Tag.DoubleTag(Double.longBitsToDouble(i64()));
            case Tag.BYTE_ARRAY: {
                int n = i32();
                if (n < 0 || n > end - pos) {
                    throw new NbtFormatException("Invalid byte array length " + n);
                }
                byte[] v = Arrays.copyOfRange(data, pos, pos + n);
                pos += n;
                return new Tag.ByteArrayTag(v);
            }
            case Tag.STRING:
                return new Tag.StringTag(readString());
            case Tag.LIST: {
                int elementType = u8();
                int n = i32();
                if (n < 0) {
                    throw new NbtFormatException("Negative list length " + n);
                }
                if (elementType == Tag.END && n > 0) {
                    throw new NbtFormatException("List of END tags with non-zero length");
                }
                if (elementType != Tag.END && n > end - pos) {
                    throw new NbtFormatException("List length " + n + " exceeds remaining buffer");
                }
                ListTag list = new ListTag((byte) elementType);
                for (int i = 0; i < n; i++) {
                    list.items().add(readPayload(elementType, depth + 1));
                }
                return list;
            }
            case Tag.COMPOUND: {
                CompoundTag compound = new CompoundTag();
                while (true) {
                    int t = u8();
                    if (t == Tag.END) {
                        break;
                    }
                    String name = readString();
                    compound.put(name, readPayload(t, depth + 1));
                }
                return compound;
            }
            case Tag.INT_ARRAY: {
                int n = i32();
                if (n < 0 || (long) n * 4L > end - pos) {
                    throw new NbtFormatException("Invalid int array length " + n);
                }
                int[] v = new int[n];
                for (int i = 0; i < n; i++) {
                    v[i] = i32();
                }
                return new Tag.IntArrayTag(v);
            }
            case Tag.LONG_ARRAY: {
                int n = i32();
                if (n < 0 || (long) n * 8L > end - pos) {
                    throw new NbtFormatException("Invalid long array length " + n);
                }
                long[] v = new long[n];
                for (int i = 0; i < n; i++) {
                    v[i] = i64();
                }
                return new Tag.LongArrayTag(v);
            }
            default:
                throw new NbtFormatException("Unknown tag type " + type);
        }
    }
}
