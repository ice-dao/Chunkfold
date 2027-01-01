package dev.chunkfold.core.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only exhaustive verifier: every frame in every pack is checked for
 * header integrity, payload CRC32C and successful decompression. Never
 * modifies the store (ChunkStore.open may truncate torn tails, this does not).
 */
public final class StoreVerifier {
    public record Report(int packs, long putFrames, long deleteFrames, long badFrames, long rawBytes,
                         long payloadBytes, long storedBytes, Map<String, Long> firstBadOffset, List<String> notes) {
        public boolean ok() {
            return badFrames == 0;
        }
    }

    private StoreVerifier() {
    }

    public static Report verify(Path dir) throws IOException {
        Path d = dir.toAbsolutePath().normalize();
        if (!Files.isDirectory(d)) {
            throw new NoSuchFileException("no such store directory: " + d);
        }
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(d, "data-*.pack")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    names.add(p.getFileName().toString());
                }
            }
        }
        Collections.sort(names);

        int packs = 0;
        long putFrames = 0;
        long deleteFrames = 0;
        long badFrames = 0;
        long rawBytes = 0;
        long payloadBytes = 0;
        long storedBytes = 0;
        Map<String, Long> firstBad = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        ByteBuffer hdr = ByteBuffer.allocate(ChunkStore.FRAME_HEADER_BYTES);
        ZstdDicts dict = null;
        Path dictFile = d.resolve(ChunkStore.DICT_FILE);
        if (Files.isRegularFile(dictFile)) {
            try {
                dict = new ZstdDicts(Files.readAllBytes(dictFile));
            } catch (RuntimeException e) {
                notes.add(ChunkStore.DICT_FILE + ": failed to load dictionary: " + e.getMessage());
            }
        }

        for (String name : names) {
            packs++;
            Path p = d.resolve(name);
            try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
                long size = ch.size();
                long pos = 0;
                while (pos < size) {
                    if (pos + ChunkStore.FRAME_HEADER_BYTES > size) {
                        badFrames++;
                        firstBad.put(name, pos);
                        notes.add(name + ": truncated frame header at " + pos + " (" + (size - pos) + " trailing bytes)");
                        break;
                    }
                    hdr.clear();
                    readFully(ch, hdr, pos);
                    hdr.flip();
                    int magic = hdr.getInt();
                    byte type = hdr.get();
                    byte codec = hdr.get();
                    byte version = hdr.get();
                    hdr.get();
                    int keyLen = hdr.getInt();
                    int rawLen = hdr.getInt();
                    int storedLen = hdr.getInt();
                    hdr.getLong();
                    int payloadCrc = hdr.getInt();
                    hdr.getInt();
                    int headerCrc = hdr.getInt();
                    String err = null;
                    if (magic != ChunkStore.FRAME_MAGIC) {
                        err = "bad frame magic";
                    } else if (version != ChunkStore.FRAME_VERSION) {
                        err = "bad frame version " + version;
                    } else if (type != ChunkStore.FRAME_PUT && type != ChunkStore.FRAME_DELETE) {
                        err = "bad frame type " + type;
                    } else if (keyLen <= 0 || keyLen > ChunkStore.MAX_KEY_BYTES || rawLen < 0
                            || rawLen > Codecs.MAX_RAW_BYTES || storedLen < 0 || storedLen > ChunkStore.MAX_STORED_BYTES) {
                        err = "bad frame lengths";
                    } else if (ManifestManager.crc32c(hdr.array(), 0, 36) != headerCrc) {
                        err = "header CRC mismatch";
                    }
                    long frameLen = (long) ChunkStore.FRAME_HEADER_BYTES + Math.max(keyLen, 0) + Math.max(storedLen, 0);
                    if (err == null && pos + frameLen > size) {
                        err = "frame extends past end of pack";
                    }
                    if (err != null) {
                        badFrames++;
                        firstBad.put(name, pos);
                        notes.add(name + ": " + err + " at offset " + pos);
                        break;
                    }
                    ByteBuffer kb = ByteBuffer.allocate(keyLen);
                    readFully(ch, kb, pos + ChunkStore.FRAME_HEADER_BYTES);
                    String key = new String(kb.array(), StandardCharsets.UTF_8);
                    if (key.isEmpty()) {
                        badFrames++;
                        firstBad.put(name, pos);
                        notes.add(name + ": empty key at offset " + pos);
                        break;
                    }
                    ByteBuffer pb = ByteBuffer.allocate(storedLen);
                    readFully(ch, pb, pos + ChunkStore.FRAME_HEADER_BYTES + keyLen);
                    byte[] stored = pb.array();
                    if (type == ChunkStore.FRAME_PUT) {
                        int actual = ManifestManager.crc32c(stored, 0, stored.length);
                        if (actual != payloadCrc) {
                            badFrames++;
                            firstBad.put(name, pos);
                            notes.add(name + ": payload CRC mismatch at offset " + pos + " key=" + key);
                            break;
                        }
                        try {
                            int codecId = codec & 0xFF;
                            if (codecId == Codecs.ZSTD_DICT) {
                                if (dict == null) {
                                    throw new IllegalStateException("dictionary compressed frame but dict.bin missing");
                                }
                                byte[] dec = dict.decompress(stored, rawLen);
                                if (dec.length != rawLen) {
                                    throw new IllegalStateException("decoded length " + dec.length + " != " + rawLen);
                                }
                            } else {
                                Codecs.decompress(codecId, stored, rawLen);
                            }
                        } catch (RuntimeException e) {
                            badFrames++;
                            firstBad.put(name, pos);
                            notes.add(name + ": decode failed at offset " + pos + " key=" + key + ": " + e.getMessage());
                            break;
                        }
                        putFrames++;
                        rawBytes += rawLen;
                        payloadBytes += storedLen;
                    } else {
                        deleteFrames++;
                    }
                    storedBytes += frameLen;
                    pos += frameLen;
                }
            }
        }
        return new Report(packs, putFrames, deleteFrames, badFrames, rawBytes, payloadBytes, storedBytes, firstBad, notes);
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long p = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, p);
            if (n < 0) {
                throw new IOException("unexpected end of pack at " + p);
            }
            p += n;
        }
    }
}
