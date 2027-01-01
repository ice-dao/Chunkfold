package dev.chunkfold.core.anvil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reader for Anvil region files (.mca) as produced by vanilla since 1.2.5
 * (with 1.20.5+ compression schemes and external .mcc payloads).
 */
public final class RegionFileReader {
    public static final int SECTOR_BYTES = 4096;

    public record Result(List<RegionChunk> chunks, List<String> errors, int[] compressionHistogram) {
    }

    private RegionFileReader() {
    }

    public static Result read(Path file, int regionX, int regionZ) throws IOException {
        List<RegionChunk> chunks = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int[] hist = new int[8];

        byte[] data;
        try {
            data = Files.readAllBytes(file);
        } catch (IOException e) {
            errors.add(file.getFileName() + ": cannot read region file: " + e.getMessage());
            return new Result(chunks, errors, hist);
        }
        if (data.length < 8192) {
            // 0-byte region files exist in vanilla worlds (empty entities/poi folders)
            return new Result(chunks, errors, hist);
        }
        for (int i = 0; i < 1024; i++) {
            int loc = be32(data, i * 4);
            if (loc == 0) {
                continue;
            }
            int lx = i & 31;
            int lz = i >>> 5;
            int sectorOffset = loc >>> 8;
            int sectorCount = loc & 0xFF;
            long posL = (long) sectorOffset * SECTOR_BYTES;
            String name = posName(regionX, regionZ, lx, lz);
            if (sectorOffset < 2 || sectorCount == 0 || posL + 5 > data.length) {
                errors.add(name + ": invalid header entry (offset=" + sectorOffset + ", sectors=" + sectorCount + ")");
                continue;
            }
            int pos = (int) posL;
            int length = be32(data, pos);
            int type = data[pos + 4] & 0xFF;
            int scheme = type & ~ChunkCompression.EXTERNAL_FLAG;
            try {
                byte[] compressed;
                if ((type & ChunkCompression.EXTERNAL_FLAG) != 0) {
                    int gx = regionX * 32 + lx;
                    int gz = regionZ * 32 + lz;
                    Path external = file.resolveSibling("c." + gx + "." + gz + ".mcc");
                    if (!Files.isRegularFile(external)) {
                        errors.add(name + ": missing external payload " + external.getFileName());
                        continue;
                    }
                    compressed = Files.readAllBytes(external);
                } else {
                    if (length <= 0) {
                        errors.add(name + ": non-positive chunk length " + length);
                        continue;
                    }
                    int start = pos + 5;
                    int payloadLen = length - 1;
                    if (start + payloadLen > data.length) {
                        errors.add(name + ": chunk payload exceeds file size");
                        continue;
                    }
                    compressed = Arrays.copyOfRange(data, start, start + payloadLen);
                }
                byte[] nbt = ChunkCompression.decompress(scheme, compressed);
                int timestamp = be32(data, 4096 + i * 4);
                if (scheme >= 0 && scheme < hist.length) {
                    hist[scheme]++;
                }
                chunks.add(new RegionChunk(lx, lz, timestamp, scheme, nbt));
            } catch (IOException | RuntimeException e) {
                errors.add(name + ": " + e);
            }
        }
        return new Result(chunks, errors, hist);
    }

    private static int be32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static String posName(int rx, int rz, int lx, int lz) {
        return "chunk[" + (rx * 32 + lx) + "," + (rz * 32 + lz) + "]";
    }
}
