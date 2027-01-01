package dev.chunkfold.core.store;

import com.github.luben.zstd.Zstd;

import java.io.ByteArrayOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Blob codecs for store frames. Ids are part of the on-disk format, never renumber them.
 */
public final class Codecs {
    public static final int RAW = 0;
    public static final int ZLIB = 1;
    public static final int ZSTD = 2;
    /** zstd with the store dictionary; handled by ChunkStore/ZstdDicts, not by this stateless codec. */
    public static final int ZSTD_DICT = 3;
    public static final int MAX_RAW_BYTES = 64 * 1024 * 1024;

    private Codecs() {
    }

    public static String name(int codec) {
        return switch (codec) {
            case RAW -> "raw";
            case ZLIB -> "zlib";
            case ZSTD -> "zstd";
            case ZSTD_DICT -> "zstd-dict";
            default -> "codec" + codec;
        };
    }

    public static int parse(String name) {
        return switch (name.toLowerCase()) {
            case "raw", "none" -> RAW;
            case "zlib" -> ZLIB;
            case "zstd" -> ZSTD;
            case "zstd-dict" -> ZSTD_DICT;
            default -> throw new IllegalArgumentException("unknown codec: " + name);
        };
    }

    public static byte[] compress(int codec, byte[] raw, int level) {
        return switch (codec) {
            case RAW -> raw.clone();
            case ZLIB -> zlibCompress(raw, level);
            case ZSTD -> Zstd.compress(raw, level <= 0 ? 3 : level);
            default -> throw new IllegalArgumentException("unknown codec: " + codec);
        };
    }

    public static byte[] decompress(int codec, byte[] stored, int rawLen) {
        if (rawLen < 0 || rawLen > MAX_RAW_BYTES) {
            throw new IllegalArgumentException("bad raw length " + rawLen);
        }
        byte[] out;
        switch (codec) {
            case RAW -> {
                if (stored.length != rawLen) {
                    throw new IllegalArgumentException("raw payload length " + stored.length + " != " + rawLen);
                }
                out = stored.clone();
            }
            case ZLIB -> out = zlibDecompress(stored, rawLen);
            case ZSTD -> out = Zstd.decompress(stored, rawLen);
            default -> throw new IllegalArgumentException("unknown codec: " + codec);
        }
        if (out.length != rawLen) {
            throw new IllegalStateException("decoded length " + out.length + " != expected " + rawLen);
        }
        return out;
    }

    private static byte[] zlibCompress(byte[] raw, int level) {
        Deflater deflater = new Deflater(level <= 0 ? Deflater.DEFAULT_COMPRESSION : level);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 3));
            byte[] buf = new byte[16384];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] zlibDecompress(byte[] data, int rawLen) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(data);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, rawLen));
            byte[] buf = new byte[16384];
            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new IllegalArgumentException("invalid zlib stream", e);
                }
                if (n == 0) {
                    if (inflater.finished()) {
                        break;
                    }
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IllegalArgumentException("truncated zlib stream");
                    }
                    continue;
                }
                out.write(buf, 0, n);
                if (out.size() > rawLen) {
                    throw new IllegalArgumentException("zlib payload exceeds declared raw length " + rawLen);
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }
}
