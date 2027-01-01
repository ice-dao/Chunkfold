package dev.chunkfold.core.anvil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * Chunk payload compression used by the Anvil region format (1.20.5+ supports
 * gzip, zlib, none and LZ4; this core currently implements the first three).
 */
public final class ChunkCompression {
    public static final int GZIP = 1;
    public static final int ZLIB = 2;
    public static final int NONE = 3;
    public static final int LZ4 = 4;
    public static final int EXTERNAL_FLAG = 0x80;
    public static final int MAX_RAW_BYTES = 64 * 1024 * 1024;

    private ChunkCompression() {
    }

    public static byte[] decompress(int scheme, byte[] data) throws IOException {
        switch (scheme) {
            case GZIP:
                try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
                    return readAllLimited(in, MAX_RAW_BYTES);
                }
            case ZLIB:
                return inflate(data);
            case NONE:
                return data;
            case LZ4:
                throw new UnsupportedCompressionException(LZ4, "LZ4 region compression is not supported yet");
            default:
                throw new UnsupportedCompressionException(scheme, "Unknown region compression scheme " + scheme);
        }
    }

    public static byte[] compressZlib(byte[] raw) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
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

    private static byte[] inflate(byte[] data) throws IOException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(data);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, Math.min(data.length * 4, 1 << 20)));
            byte[] buf = new byte[16384];
            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (DataFormatException e) {
                    throw new IOException("Invalid zlib stream", e);
                }
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IOException("Truncated zlib stream");
                    }
                    continue;
                }
                out.write(buf, 0, n);
                if (out.size() > MAX_RAW_BYTES) {
                    throw new IOException("Chunk NBT exceeds " + MAX_RAW_BYTES + " bytes");
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static byte[] readAllLimited(GZIPInputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > max) {
                throw new IOException("Chunk NBT exceeds " + max + " bytes");
            }
        }
        return out.toByteArray();
    }
}
