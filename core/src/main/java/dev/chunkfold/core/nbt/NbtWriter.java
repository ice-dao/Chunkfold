package dev.chunkfold.core.nbt;

import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;

import java.util.Arrays;
import java.util.Map;

/**
 * Writer for the binary NBT format, byte-compatible with vanilla's output
 * (big-endian, modified UTF-8 strings, compound preserved in insertion order).
 */
public final class NbtWriter {

    static final class Buf {
        byte[] a = new byte[4096];
        int n;

        void ensure(int add) {
            if (n + add > a.length) {
                int cap = Math.max(a.length * 2, n + add);
                a = Arrays.copyOf(a, cap);
            }
        }

        void u8(int v) {
            ensure(1);
            a[n++] = (byte) v;
        }

        void u16(int v) {
            ensure(2);
            a[n++] = (byte) (v >>> 8);
            a[n++] = (byte) v;
        }

        void i32(int v) {
            ensure(4);
            a[n++] = (byte) (v >>> 24);
            a[n++] = (byte) (v >>> 16);
            a[n++] = (byte) (v >>> 8);
            a[n++] = (byte) v;
        }

        void i64(long v) {
            ensure(8);
            a[n++] = (byte) (v >>> 56);
            a[n++] = (byte) (v >>> 48);
            a[n++] = (byte) (v >>> 40);
            a[n++] = (byte) (v >>> 32);
            a[n++] = (byte) (v >>> 24);
            a[n++] = (byte) (v >>> 16);
            a[n++] = (byte) (v >>> 8);
            a[n++] = (byte) v;
        }

        void bytes(byte[] b, int off, int len) {
            ensure(len);
            System.arraycopy(b, off, a, n, len);
            n += len;
        }

        byte[] toArray() {
            return Arrays.copyOf(a, n);
        }
    }

    private NbtWriter() {
    }

    public static byte[] writeRoot(CompoundTag root) {
        Buf b = new Buf();
        b.u8(Tag.COMPOUND);
        writeString(b, "");
        writePayload(b, root);
        return b.toArray();
    }

    public static byte[] writePayload(Tag tag) {
        Buf b = new Buf();
        writePayload(b, tag);
        return b.toArray();
    }

    public static long sizeOf(Tag tag) {
        Buf b = new Buf();
        writePayload(b, tag);
        return b.n;
    }

    public static int utfLength(String s) {
        int len = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                len += 1;
            } else if (c <= 0x07FF) {
                len += 2;
            } else {
                len += 3;
            }
        }
        return len;
    }

    static void writeString(Buf b, String s) {
        int byteLen = utfLength(s);
        if (byteLen > 65535) {
            throw new NbtFormatException("String too long for NBT: " + byteLen + " bytes");
        }
        b.u16(byteLen);
        b.ensure(byteLen);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                b.a[b.n++] = (byte) c;
            } else if (c <= 0x07FF) {
                b.a[b.n++] = (byte) (0xC0 | ((c >> 6) & 0x1F));
                b.a[b.n++] = (byte) (0x80 | (c & 0x3F));
            } else {
                b.a[b.n++] = (byte) (0xE0 | ((c >> 12) & 0x0F));
                b.a[b.n++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                b.a[b.n++] = (byte) (0x80 | (c & 0x3F));
            }
        }
    }

    static void writePayload(Buf b, Tag tag) {
        switch (tag) {
            case Tag.ByteTag t -> b.u8(t.value());
            case Tag.ShortTag t -> b.u16(t.value() & 0xFFFF);
            case Tag.IntTag t -> b.i32(t.value());
            case Tag.LongTag t -> b.i64(t.value());
            case Tag.FloatTag t -> b.i32(Float.floatToRawIntBits(t.value()));
            case Tag.DoubleTag t -> b.i64(Double.doubleToRawLongBits(t.value()));
            case Tag.ByteArrayTag t -> {
                b.i32(t.value().length);
                b.bytes(t.value(), 0, t.value().length);
            }
            case Tag.StringTag t -> writeString(b, t.value());
            case Tag.ListTag t -> {
                b.u8(t.elementType());
                b.i32(t.size());
                for (Tag e : t.items()) {
                    writePayload(b, e);
                }
            }
            case Tag.CompoundTag t -> {
                for (Map.Entry<String, Tag> e : t.entries().entrySet()) {
                    b.u8(e.getValue().typeId());
                    writeString(b, e.getKey());
                    writePayload(b, e.getValue());
                }
                b.u8(Tag.END);
            }
            case Tag.IntArrayTag t -> {
                b.i32(t.value().length);
                for (int v : t.value()) {
                    b.i32(v);
                }
            }
            case Tag.LongArrayTag t -> {
                b.i32(t.value().length);
                for (long v : t.value()) {
                    b.i64(v);
                }
            }
        }
    }
}
