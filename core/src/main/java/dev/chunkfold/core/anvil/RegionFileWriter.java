package dev.chunkfold.core.anvil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Writer for Anvil region files. Used by the round-trip harness and later by
 * the export path. Chunks whose compressed payload cannot fit into 255 sectors
 * are written to an external c.<x>.<z>.mcc file next to the region file.
 */
public final class RegionFileWriter {
    public static final int SECTOR_BYTES = 4096;
    /** 4-byte length + 1-byte scheme + payload must stay within 255 sectors. */
    public static final int MAX_INLINE_PAYLOAD = 255 * SECTOR_BYTES - 5;

    public record Stats(int chunks, int externalChunks, long bytes) {
    }

    private RegionFileWriter() {
    }

    public static Stats write(Path file, int regionX, int regionZ, List<RawChunk> chunks) throws IOException {
        byte[] header = new byte[2 * SECTOR_BYTES];
        ByteArrayOutputStream body = new ByteArrayOutputStream(1 << 20);
        int nextSector = 2;
        int externalCount = 0;

        for (RawChunk chunk : chunks) {
            if (chunk.localX() < 0 || chunk.localX() > 31 || chunk.localZ() < 0 || chunk.localZ() > 31) {
                throw new IllegalArgumentException("Chunk outside region: " + chunk.localX() + "," + chunk.localZ());
            }
            int index = chunk.localX() + chunk.localZ() * 32;
            byte[] compressed = ChunkCompression.compressZlib(chunk.nbt());

            int lengthField;
            int typeField;
            byte[] payload;
            if (compressed.length > MAX_INLINE_PAYLOAD) {
                int gx = regionX * 32 + chunk.localX();
                int gz = regionZ * 32 + chunk.localZ();
                Path external = file.resolveSibling("c." + gx + "." + gz + ".mcc");
                Files.write(external, compressed);
                lengthField = 1;
                typeField = ChunkCompression.EXTERNAL_FLAG | ChunkCompression.ZLIB;
                payload = new byte[0];
                externalCount++;
            } else {
                lengthField = compressed.length + 1;
                typeField = ChunkCompression.ZLIB;
                payload = compressed;
            }

            int total = 4 + 1 + payload.length;
            int sectors = (total + SECTOR_BYTES - 1) / SECTOR_BYTES;
            putBE32(header, index * 4, (nextSector << 8) | (sectors & 0xFF));
            putBE32(header, SECTOR_BYTES + index * 4, chunk.timestamp());

            body.write(lengthField >>> 24);
            body.write(lengthField >>> 16);
            body.write(lengthField >>> 8);
            body.write(lengthField);
            body.write(typeField);
            body.write(payload);
            int padding = sectors * SECTOR_BYTES - total;
            body.write(new byte[padding], 0, padding);
            nextSector += sectors;
        }

        ByteArrayOutputStream all = new ByteArrayOutputStream(header.length + body.size());
        all.write(header);
        body.writeTo(all);
        byte[] bytes = all.toByteArray();
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.write(file, bytes);
        return new Stats(chunks.size(), externalCount, bytes.length);
    }

    private static void putBE32(byte[] buf, int off, int v) {
        buf[off] = (byte) (v >>> 24);
        buf[off + 1] = (byte) (v >>> 16);
        buf[off + 2] = (byte) (v >>> 8);
        buf[off + 3] = (byte) v;
    }
}
