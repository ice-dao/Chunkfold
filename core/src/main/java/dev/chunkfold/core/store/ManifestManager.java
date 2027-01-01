package dev.chunkfold.core.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;

/**
 * Two-slot CRC protected manifest file (manifest.cfold, 8192 bytes).
 * Slot layout (big-endian):
 *   0  int  magic 0x43464D4E ("CFMN")
 *   4  int  format version
 *   8  long sequence
 *   16 int  payload length
 *   20 int  payload CRC32C
 *   24 int  header CRC32C (over bytes 0..23)
 *   28 ..  payload (UTF-8 key=value lines), zero padded to 4096
 */
final class ManifestManager {
    static final String FILE_NAME = "manifest.cfold";
    static final int SLOT_BYTES = 4096;
    static final int HEADER_BYTES = 28;
    static final int MAGIC = 0x43464D4E;

    record Loaded(ManifestData data, long seq, boolean valid) {
    }

    private ManifestManager() {
    }

    static Loaded load(Path dir) throws IOException {
        Path file = dir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return new Loaded(null, 0, false);
        }
        byte[] all = Files.readAllBytes(file);
        Loaded best = null;
        for (int slot = 0; slot < 2; slot++) {
            int off = slot * SLOT_BYTES;
            if (all.length < off + HEADER_BYTES) {
                continue;
            }
            ByteBuffer bb = ByteBuffer.wrap(all, off, HEADER_BYTES);
            int magic = bb.getInt();
            int fmt = bb.getInt();
            long seq = bb.getLong();
            int len = bb.getInt();
            int payloadCrc = bb.getInt();
            int headerCrc = bb.getInt();
            if (magic != MAGIC || fmt != ManifestData.FORMAT_VERSION) {
                continue;
            }
            if (len <= 0 || len > SLOT_BYTES - HEADER_BYTES || off + HEADER_BYTES + len > all.length) {
                continue;
            }
            if (crc32c(all, off, 24) != headerCrc) {
                continue;
            }
            if (crc32c(all, off + HEADER_BYTES, len) != payloadCrc) {
                continue;
            }
            ManifestData data = ManifestData.parse(new String(all, off + HEADER_BYTES, len, StandardCharsets.UTF_8));
            if (data == null) {
                continue;
            }
            if (best == null || seq > best.seq) {
                best = new Loaded(data, seq, true);
            }
        }
        return best == null ? new Loaded(null, 0, false) : best;
    }

    static void write(Path dir, ManifestData data, long seq) throws IOException {
        byte[] payload = data.serialize().getBytes(StandardCharsets.UTF_8);
        if (payload.length > SLOT_BYTES - HEADER_BYTES) {
            throw new IOException("manifest payload too large: " + payload.length);
        }
        ByteBuffer slot = ByteBuffer.allocate(SLOT_BYTES);
        slot.putInt(MAGIC);
        slot.putInt(ManifestData.FORMAT_VERSION);
        slot.putLong(seq);
        slot.putInt(payload.length);
        slot.putInt(crc32c(payload, 0, payload.length));
        slot.putInt(crc32c(slot.array(), 0, 24));
        slot.put(payload);

        Path file = dir.resolve(FILE_NAME);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            if (ch.size() < (long) SLOT_BYTES * 2) {
                ByteBuffer zeros = ByteBuffer.allocate(SLOT_BYTES * 2);
                long p = 0;
                while (zeros.hasRemaining()) {
                    p += ch.write(zeros, p);
                }
            }
            long offset = (seq & 1L) == 0 ? 0L : SLOT_BYTES;
            ByteBuffer buf = ByteBuffer.wrap(slot.array());
            long p = offset;
            while (buf.hasRemaining()) {
                p += ch.write(buf, p);
            }
            ch.force(true);
        }
    }

    static int crc32c(byte[] data, int off, int len) {
        CRC32C crc = new CRC32C();
        crc.update(data, off, len);
        return (int) crc.getValue();
    }
}
