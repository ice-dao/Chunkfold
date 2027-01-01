package dev.chunkfold.core.store;

import com.github.luben.zstd.ZstdDictTrainer;
import dev.chunkfold.core.sem.ChunkContent;
import dev.chunkfold.core.sem.ChunkSem;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32C;

/**
 * Append-only chunk blob store (format v1).
 *
 * Layout of a store directory:
 *   manifest.cfold           two CRC protected slots, alternating writes
 *   data-000001.pack ...    append-only pack files with CRC32C protected frames
 *
 * A frame is 40-byte header + UTF-8 key + stored payload. Record order is
 * (pack sequence, frame offset); the last PUT or DELETE for a key wins.
 * Complete frames beyond the manifest checkpoint are re-verified on open;
 * an invalid tail is truncated, an invalid frame inside the checkpointed
 * region marks the pack degraded (no further appends, compaction heals it).
 */
public final class ChunkStore implements Closeable {
    public static final int FRAME_HEADER_BYTES = 40;
    public static final int FRAME_MAGIC = 0x43464C44; // "CFLD"
    public static final int FRAME_VERSION = 1;
    public static final byte FRAME_PUT = 1;
    public static final byte FRAME_DELETE = 2;
    /** Frame flag: payload is a ChunkSem-normalized chunk (may reference section blobs). */
    public static final int FLAG_NORMALIZED = 1;
    public static final String DICT_FILE = "dict.bin";
    /**
     * Record key prefix for terrain regen markers: "~regen/" + chunk key, payload is the
     * ASCII hex content hash (see ChunkContent). A marker means the chunk record is absent on
     * purpose because its content equals what the generator produces for the recorded fingerprint.
     */
    public static final String REGEN_PREFIX = "~regen/";
    public static final int MAX_KEY_BYTES = 512;
    public static final int MAX_STORED_BYTES = Codecs.MAX_RAW_BYTES + 1024 * 1024;

    public record Location(String pack, long frameOffset, long payloadOffset, int frameLength,
                           int codec, int rawLen, int storedLen, long timestamp, int payloadCrc, int flags) {
    }

    public record CompactResult(int records, long rawBytes, long storedBytes,
                                long fileBytesBefore, long fileBytesAfter, long elapsedMs,
                                int droppedOrphanBlobs) {
    }

    public record DictResult(int dictBytes, int samples, long sampleBytes, String sha256) {
    }

    private static final class PackState {
        final String name;
        final FileChannel channel;
        long validEnd;
        long checkpoint;
        boolean degraded;
        boolean retired;

        PackState(String name, FileChannel channel) {
            this.name = name;
            this.channel = channel;
        }
    }

    private final Path dir;
    private final ManifestData manifest;
    private long manifestSeq;
    private final Map<String, PackState> packs = new ConcurrentHashMap<>();
    private volatile ConcurrentHashMap<String, Location> index = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    private final List<String> pendingDelete = new ArrayList<>();
    /** chunk key -> content hash, for chunks currently stored as regen markers. */
    private final Map<String, String> regen = new ConcurrentHashMap<>();
    private ZstdDicts dict;
    private boolean rebuilt;
    private boolean closed;

    private ChunkStore(Path dir, ManifestData manifest, long manifestSeq) {
        this.dir = dir;
        this.manifest = manifest;
        this.manifestSeq = manifestSeq;
    }

    // ------------------------------------------------------------------ lifecycle

    public static ChunkStore create(Path dir, StoreConfig config) throws IOException {
        Path d = dir.toAbsolutePath().normalize();
        if (Files.exists(d.resolve(ManifestManager.FILE_NAME))) {
            throw new IOException("store already exists: " + d);
        }
        Files.createDirectories(d);
        ManifestData m = new ManifestData();
        m.storeUuid = UUID.randomUUID().toString();
        m.createdEpochMs = System.currentTimeMillis();
        m.config = config == null ? StoreConfig.defaults() : config;
        m.activePack = "";
        m.nextPackSeq = 1;
        ManifestManager.write(d, m, 1);
        return new ChunkStore(d, m, 1);
    }

    public static ChunkStore open(Path dir) throws IOException {
        Path d = dir.toAbsolutePath().normalize();
        List<String> diskPacks = listPackFiles(d);
        ManifestManager.Loaded loaded = ManifestManager.load(d);
        ManifestData m;
        long seq;
        boolean rebuilt;
        List<String> early = new ArrayList<>();

        if (loaded.valid()) {
            m = loaded.data();
            seq = loaded.seq();
            rebuilt = false;
        } else if (!diskPacks.isEmpty()) {
            m = new ManifestData();
            m.storeUuid = "rebuilt-" + UUID.randomUUID();
            m.createdEpochMs = System.currentTimeMillis();
            m.config = StoreConfig.defaults();
            m.activePack = "";
            m.nextPackSeq = 1;
            for (String name : diskPacks) {
                m.checkpoints.put(name, 0L);
                m.nextPackSeq = Math.max(m.nextPackSeq, parsePackSeq(name) + 1);
            }
            seq = 0;
            rebuilt = true;
            early.add("manifest missing or invalid; rebuilt from " + diskPacks.size()
                    + " pack file(s) using a full checksum scan");
        } else {
            throw new NoSuchFileException("not a chunkfold store: " + d);
        }

        ChunkStore store = new ChunkStore(d, m, seq);
        store.rebuilt = rebuilt;
        store.warnings.addAll(early);

        if (m.dictSha != null && !m.dictSha.isEmpty()) {
            Path dictFile = d.resolve(DICT_FILE);
            if (!Files.isRegularFile(dictFile)) {
                throw new IOException("store expects zstd dictionary " + dictFile + " (sha256 " + m.dictSha + ") which is missing");
            }
            byte[] dictBytes = Files.readAllBytes(dictFile);
            String actual = ChunkSem.sha256Hex(dictBytes);
            if (!actual.equals(m.dictSha)) {
                throw new IOException("zstd dictionary checksum mismatch: expected " + m.dictSha + " got " + actual);
            }
            store.dict = new ZstdDicts(dictBytes);
        }

        List<String> names = new ArrayList<>(m.checkpoints.keySet());
        Collections.sort(names);
        for (String name : names) {
            Path p = d.resolve(name);
            if (!Files.isRegularFile(p)) {
                m.checkpoints.remove(name);
                store.warnings.add(name + ": listed in manifest but missing on disk");
                continue;
            }
            FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE);
            PackState ps = new PackState(name, ch);
            ps.checkpoint = m.checkpoints.getOrDefault(name, 0L);
            store.packs.put(name, ps);
        }

        if (!rebuilt) {
            for (String name : diskPacks) {
                if (!m.checkpoints.containsKey(name)) {
                    try {
                        Files.deleteIfExists(d.resolve(name));
                        store.warnings.add(name + ": orphan pack deleted");
                    } catch (IOException e) {
                        store.warnings.add(name + ": orphan pack could not be deleted: " + e.getMessage());
                    }
                }
            }
        }

        if (!m.activePack.isEmpty() && !store.packs.containsKey(m.activePack)) {
            store.warnings.add("active pack " + m.activePack + " is missing; a fresh pack will be started");
            m.activePack = "";
        }
        for (String name : store.packs.keySet()) {
            m.nextPackSeq = Math.max(m.nextPackSeq, parsePackSeq(name) + 1);
        }

        boolean manifestDirty = rebuilt;
        List<String> sortedNames = new ArrayList<>(store.packs.keySet());
        Collections.sort(sortedNames);
        for (String name : sortedNames) {
            PackState ps = store.packs.get(name);
            scanPack(ps, store.index, store.warnings);
            if (!ps.degraded && ps.validEnd != ps.checkpoint) {
                ps.checkpoint = ps.validEnd;
                m.checkpoints.put(name, ps.validEnd);
                manifestDirty = true;
            }
        }
        if (manifestDirty) {
            store.manifestSeq++;
            ManifestManager.write(d, m, store.manifestSeq);
        }
        store.loadRegenMarkers();
        return store;
    }

    private void loadRegenMarkers() {
        List<String> markerKeys = new ArrayList<>();
        for (String k : index.keySet()) {
            if (k.startsWith(REGEN_PREFIX)) {
                markerKeys.add(k);
            }
        }
        for (String markerKey : markerKeys) {
            Location loc = index.get(markerKey);
            if (loc == null) {
                continue;
            }
            try {
                String hash = new String(readLocation(loc), StandardCharsets.US_ASCII).trim();
                if (!hash.isEmpty()) {
                    regen.put(markerKey.substring(REGEN_PREFIX.length()), hash);
                }
            } catch (IOException e) {
                warnings.add(markerKey + ": unreadable regen marker ignored (" + e.getMessage() + ")");
            }
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (lock) {
            if (closed) {
                return;
            }
            flush();
            closed = true;
            for (PackState p : packs.values()) {
                try {
                    p.channel.close();
                } catch (IOException ignored) {
                }
            }
            for (String name : pendingDelete) {
                try {
                    Files.deleteIfExists(dir.resolve(name));
                } catch (IOException ignored) {
                }
            }
            pendingDelete.clear();
        }
    }

    // ------------------------------------------------------------------ public API

    public Path dir() {
        return dir;
    }

    public StoreConfig config() {
        return manifest.config;
    }

    public boolean rebuiltManifest() {
        return rebuilt;
    }

    public List<String> warnings() {
        synchronized (warnings) {
            return new ArrayList<>(warnings);
        }
    }

    public int size() {
        return index.size();
    }

    public Set<String> keys() {
        return Collections.unmodifiableSet(index.keySet());
    }

    public Location meta(String key) {
        return index.get(key);
    }

    public void put(String key, byte[] raw, long timestamp) throws IOException {
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length == 0 || keyBytes.length > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("key length must be 1.." + MAX_KEY_BYTES + " bytes");
        }
        if (raw.length > Codecs.MAX_RAW_BYTES) {
            throw new IllegalArgumentException("record too large: " + raw.length);
        }
        int semFlags = manifest.config.flags();
        ChunkSem.Norm norm = null;
        if ((semFlags & ChunkSem.ALL) != 0 && !key.startsWith(ChunkSem.BLOB_PREFIX)) {
            norm = ChunkSem.normalize(raw, semFlags);
        }
        synchronized (lock) {
            ensureOpen();
            String marker = regen.get(key);
            if (marker != null) {
                String incoming = ChunkContent.hash(raw);
                if (marker.equals(incoming)) {
                    // the game re-saved a pure generator chunk; keep the marker instead of storing it
                    return;
                }
                // Lower-status intermediate chunks (proto neighbours generated while probing
                // another chunk) are deterministic generator output too: ignore them and keep
                // the marker. Only a full-status chunk with different content is an edit.
                if (!"minecraft:full".equals(ChunkContent.status(raw))) {
                    return;
                }
                clearRegenLocked(key);
            }
            if (norm != null) {
                for (ChunkSem.Blob b : norm.blobs()) {
                    String blobKey = ChunkSem.BLOB_PREFIX + b.hash();
                    if (!index.containsKey(blobKey)) {
                        putLocked(blobKey, b.bytes(), timestamp, 0);
                    }
                }
                putLocked(key, norm.main(), timestamp, FLAG_NORMALIZED);
            } else {
                putLocked(key, raw, timestamp, 0);
            }
        }
    }

    private void putLocked(String key, byte[] raw, long timestamp, int flags) throws IOException {
        if (raw.length > Codecs.MAX_RAW_BYTES) {
            throw new IllegalArgumentException("record too large: " + raw.length);
        }
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        int codec = manifest.config.defaultCodec();
        if (codec == Codecs.ZSTD && dict != null) {
            codec = Codecs.ZSTD_DICT;
        }
        byte[] stored = compressWith(codec, raw, manifest.config.defaultLevel());
        if (stored.length > MAX_STORED_BYTES) {
            throw new IllegalStateException("compressed record too large: " + stored.length);
        }
        int crc = ManifestManager.crc32c(stored, 0, stored.length);
        byte[] frame = buildFrame(FRAME_PUT, (byte) codec, flags, keyBytes, raw.length, stored, timestamp, crc);
        PackState ps = ensureWritable(frame.length);
        writeFully(ps.channel, frame, ps.validEnd);
        Location loc = new Location(ps.name, ps.validEnd, ps.validEnd + FRAME_HEADER_BYTES + keyBytes.length,
                frame.length, codec, raw.length, stored.length, timestamp, crc, flags);
        ps.validEnd += frame.length;
        index.put(key, loc);
    }

    /** Deletes the chunk record and any regen marker for the key. */
    public boolean delete(String key) throws IOException {
        synchronized (lock) {
            ensureOpen();
            boolean removed = deleteRecordLocked(key);
            if (regen.containsKey(key)) {
                clearRegenLocked(key);
                removed = true;
            }
            return removed;
        }
    }

    private boolean deleteRecordLocked(String key) throws IOException {
        if (!index.containsKey(key)) {
            return false;
        }
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        byte[] frame = buildFrame(FRAME_DELETE, (byte) 0, 0, keyBytes, 0, new byte[0], 0L, 0);
        PackState ps = ensureWritable(frame.length);
        writeFully(ps.channel, frame, ps.validEnd);
        ps.validEnd += frame.length;
        index.remove(key);
        return true;
    }

    // ------------------------------------------------------------------ terrain regen markers

    /** Content hash of the regen marker for a chunk key, or null when the chunk has no marker. */
    public String regenHash(String key) {
        return regen.get(key);
    }

    public int regenCount() {
        return regen.size();
    }

    public Set<String> regenKeys() {
        return new LinkedHashSet<>(regen.keySet());
    }

    /** Marks a chunk as equal to generator output: stores the marker and removes the chunk record. */
    public void markRegen(String key, String contentHash, long timestamp) throws IOException {
        if (key.startsWith(REGEN_PREFIX)) {
            throw new IllegalArgumentException("reserved key prefix");
        }
        synchronized (lock) {
            ensureOpen();
            deleteRecordLocked(key);
            putLocked(REGEN_PREFIX + key, contentHash.getBytes(StandardCharsets.US_ASCII), timestamp, 0);
            regen.put(key, contentHash);
        }
    }

    /** Removes the regen marker of a key (the chunk record stays absent, i.e. the chunk is deleted). */
    public boolean clearRegen(String key) throws IOException {
        synchronized (lock) {
            ensureOpen();
            if (!regen.containsKey(key)) {
                return false;
            }
            clearRegenLocked(key);
            return true;
        }
    }

    private void clearRegenLocked(String key) throws IOException {
        deleteRecordLocked(REGEN_PREFIX + key);
        regen.remove(key);
    }

    /** Records the generator fingerprint and turns the terrain diff flag on. */
    public void enableDiff(String fingerprint) throws IOException {
        if (fingerprint == null || fingerprint.isEmpty()) {
            throw new IllegalArgumentException("fingerprint required");
        }
        synchronized (lock) {
            ensureOpen();
            manifest.config = manifest.config.withFlags(manifest.config.flags() | ChunkSem.DIFF_TERRAIN);
            manifest.genFingerprint = fingerprint;
            manifestSeq++;
            ManifestManager.write(dir, manifest, manifestSeq);
        }
    }

    /** Clears the terrain diff flag and the recorded fingerprint. Markers are kept as markers. */
    public void disableDiff() throws IOException {
        synchronized (lock) {
            ensureOpen();
            manifest.config = manifest.config.withFlags(manifest.config.flags() & ~ChunkSem.DIFF_TERRAIN);
            manifest.genFingerprint = "";
            manifestSeq++;
            ManifestManager.write(dir, manifest, manifestSeq);
        }
    }

    public String genFingerprint() {
        return manifest.genFingerprint == null ? "" : manifest.genFingerprint;
    }

    public byte[] get(String key) throws IOException {
        if (regen.containsKey(key)) {
            return null;
        }
        Location loc = index.get(key);
        if (loc == null) {
            return null;
        }
        byte[] raw = readLocation(loc);
        if ((loc.flags() & FLAG_NORMALIZED) == 0) {
            return raw;
        }
        return ChunkSem.restore(raw, hash -> {
            Location bl = index.get(ChunkSem.BLOB_PREFIX + hash);
            if (bl == null) {
                return null;
            }
            return readLocation(bl);
        });
    }

    public void flush() throws IOException {
        synchronized (lock) {
            ensureOpen();
            boolean changed = false;
            for (PackState p : packs.values()) {
                if (p.retired || p.degraded) {
                    continue;
                }
                if (p.validEnd > p.checkpoint) {
                    p.channel.force(true);
                    p.checkpoint = p.validEnd;
                    manifest.checkpoints.put(p.name, p.validEnd);
                    changed = true;
                }
            }
            if (changed) {
                manifestSeq++;
                ManifestManager.write(dir, manifest, manifestSeq);
            }
        }
    }

    /** Rewrites all live records (and referenced section blobs) into a fresh pack, then swaps the manifest. */
    public CompactResult compact(int coldLevel) throws IOException {
        synchronized (lock) {
            ensureOpen();
            long t0 = System.currentTimeMillis();
            long before = packFilesBytes();

            // Sections that no live normalized chunk references any more are garbage.
            Set<String> referenced = new HashSet<>();
            for (Map.Entry<String, Location> e : index.entrySet()) {
                Location loc = e.getValue();
                if ((loc.flags() & FLAG_NORMALIZED) != 0) {
                    for (String ref : ChunkSem.collectRefs(readLocation(loc))) {
                        referenced.add(ChunkSem.BLOB_PREFIX + ref);
                    }
                }
            }

            PackState target = createPackFile();
            ConcurrentHashMap<String, Location> newIndex = new ConcurrentHashMap<>();
            long rawTotal = 0;
            long storedTotal = 0;
            int count = 0;
            int droppedBlobs = 0;

            List<Map.Entry<String, Location>> entries = new ArrayList<>(index.entrySet());
            entries.sort(Map.Entry.comparingByKey());
            int codec = manifest.config.coldCodec();
            if (codec == Codecs.ZSTD && dict != null) {
                codec = Codecs.ZSTD_DICT;
            }
            for (Map.Entry<String, Location> e : entries) {
                String key = e.getKey();
                if (key.startsWith(ChunkSem.BLOB_PREFIX) && !referenced.contains(key)) {
                    droppedBlobs++;
                    continue;
                }
                Location loc = e.getValue();
                byte[] raw = readLocation(loc);
                byte[] stored = compressWith(codec, raw, coldLevel);
                int crc = ManifestManager.crc32c(stored, 0, stored.length);
                byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
                byte[] frame = buildFrame(FRAME_PUT, (byte) codec, loc.flags(), keyBytes, raw.length, stored, loc.timestamp(), crc);
                writeFully(target.channel, frame, target.validEnd);
                newIndex.put(key, new Location(target.name, target.validEnd,
                        target.validEnd + FRAME_HEADER_BYTES + keyBytes.length, frame.length,
                        codec, raw.length, stored.length, loc.timestamp(), crc, loc.flags()));
                target.validEnd += frame.length;
                rawTotal += raw.length;
                storedTotal += frame.length;
                count++;
            }
            target.channel.force(true);
            target.checkpoint = target.validEnd;

            Set<String> oldNames = new LinkedHashSet<>();
            for (PackState p : packs.values()) {
                if (p != target) {
                    p.retired = true;
                    oldNames.add(p.name);
                }
            }
            manifest.checkpoints.clear();
            manifest.checkpoints.put(target.name, target.validEnd);
            manifest.activePack = target.name;
            manifestSeq++;
            ManifestManager.write(dir, manifest, manifestSeq);
            index = newIndex;

            for (String name : oldNames) {
                try {
                    Files.deleteIfExists(dir.resolve(name));
                } catch (IOException ex) {
                    pendingDelete.add(name);
                }
            }
            long after = packFilesBytes();
            return new CompactResult(count, rawTotal, storedTotal, before, after, System.currentTimeMillis() - t0, droppedBlobs);
        }
    }

    /**
     * Trains a zstd dictionary on a sample of live payloads and persists it as dict.bin.
     * A dictionary is fixed for the lifetime of a store: retraining would make frames
     * written with the old dictionary unreadable, so this refuses once dictSha is set.
     */
    public DictResult trainDict(int dictSize, long sampleBudget, int maxSamples) throws IOException {
        if (dictSize < 256 || dictSize > 1024 * 1024) {
            throw new IllegalArgumentException("dictionary size must be 256..1048576 bytes");
        }
        synchronized (lock) {
            ensureOpen();
            if (dict != null || (manifest.dictSha != null && !manifest.dictSha.isEmpty())) {
                throw new IOException("store already has a dictionary; a store dictionary is fixed at creation");
            }
            List<Map.Entry<String, Location>> entries = new ArrayList<>(index.entrySet());
            entries.sort(Map.Entry.comparingByKey());
            if (entries.isEmpty()) {
                throw new IOException("store is empty, nothing to train on");
            }
            long totalRaw = 0;
            for (Map.Entry<String, Location> e : entries) {
                totalRaw += e.getValue().rawLen();
            }
            double avg = totalRaw / (double) entries.size();
            int stride = Math.max(1, (int) Math.floor(entries.size() * avg / Math.max(1, sampleBudget)));
            List<byte[]> samples = new ArrayList<>();
            long sampleBytes = 0;
            for (int i = 0; i < entries.size() && sampleBytes < sampleBudget && samples.size() < maxSamples; i += stride) {
                byte[] raw = readLocation(entries.get(i).getValue());
                samples.add(raw);
                sampleBytes += raw.length;
            }
            if (samples.size() < 8) {
                throw new IOException("too few samples to train a dictionary: " + samples.size());
            }
            byte[] trained;
            try {
                ZstdDictTrainer trainer = new ZstdDictTrainer((int) Math.min(Integer.MAX_VALUE - 8, Math.max(sampleBytes, dictSize * 2L)), dictSize);
                for (byte[] s : samples) {
                    trainer.addSample(s);
                }
                trained = trainer.trainSamples();
            } catch (RuntimeException e) {
                throw new IOException("dictionary training failed: " + e.getMessage(), e);
            }
            if (trained == null || trained.length == 0) {
                throw new IOException("dictionary training produced an empty dictionary");
            }
            String sha = ChunkSem.sha256Hex(trained);
            writeFileDurably(dir.resolve(DICT_FILE), trained);
            manifest.dictSha = sha;
            manifestSeq++;
            ManifestManager.write(dir, manifest, manifestSeq);
            dict = new ZstdDicts(trained);
            return new DictResult(trained.length, samples.size(), sampleBytes, sha);
        }
    }

    public boolean hasDictionary() {
        return dict != null;
    }

    public StoreStats stats() throws IOException {
        ConcurrentHashMap<String, Location> idx = index;
        long raw = 0;
        long payload = 0;
        long frames = 0;
        Map<Integer, long[]> by = new java.util.TreeMap<>();
        for (Location l : idx.values()) {
            raw += l.rawLen();
            payload += l.storedLen();
            frames += l.frameLength();
            long[] a = by.computeIfAbsent(l.codec(), k -> new long[4]);
            a[0]++;
            a[1] += l.rawLen();
            a[2] += l.storedLen();
            a[3] += l.frameLength();
        }
        long files = 0;
        for (String name : listPackFiles(dir)) {
            try {
                files += Files.size(dir.resolve(name));
            } catch (IOException ignored) {
            }
        }
        return new StoreStats(idx.size(), manifest.checkpoints.size(), files, raw, payload, frames, by);
    }

    // ------------------------------------------------------------------ internals

    private byte[] readLocation(Location loc) throws IOException {
        PackState ps = packs.get(loc.pack());
        if (ps == null) {
            throw new IOException("pack no longer available: " + loc.pack());
        }
        ByteBuffer buf = ByteBuffer.allocate(loc.storedLen());
        readFully(ps.channel, buf, loc.payloadOffset());
        byte[] stored = buf.array();
        if (ManifestManager.crc32c(stored, 0, stored.length) != loc.payloadCrc()) {
            throw new IOException("payload checksum mismatch: " + loc.pack() + "@" + loc.frameOffset());
        }
        return decompressWith(loc.codec(), stored, loc.rawLen());
    }

    private byte[] compressWith(int codec, byte[] raw, int level) {
        if (codec == Codecs.ZSTD_DICT) {
            requireDict();
            return dict.compress(raw, level <= 0 ? 3 : level);
        }
        return Codecs.compress(codec, raw, level);
    }

    private byte[] decompressWith(int codec, byte[] stored, int rawLen) {
        if (codec == Codecs.ZSTD_DICT) {
            requireDict();
            byte[] out = dict.decompress(stored, rawLen);
            if (out.length != rawLen) {
                throw new IllegalStateException("decoded length " + out.length + " != expected " + rawLen);
            }
            return out;
        }
        return Codecs.decompress(codec, stored, rawLen);
    }

    private void requireDict() {
        if (dict == null) {
            throw new IllegalStateException("store contains dictionary compressed frames but dict.bin is not loaded");
        }
    }

    private static void writeFileDurably(Path file, byte[] data) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            writeFully(ch, data, 0);
            ch.force(true);
        }
    }

    private PackState ensureWritable(int frameLength) throws IOException {
        PackState ps = manifest.activePack.isEmpty() ? null : packs.get(manifest.activePack);
        boolean needNew = ps == null || ps.retired || ps.degraded
                || (ps.validEnd > 0 && ps.validEnd + frameLength > manifest.config.packSizeTarget());
        if (needNew) {
            rotate();
            ps = packs.get(manifest.activePack);
        }
        return ps;
    }

    private void rotate() throws IOException {
        checkpointAll();
        PackState np = createPackFile();
        manifest.checkpoints.put(np.name, 0L);
        manifest.activePack = np.name;
        manifestSeq++;
        ManifestManager.write(dir, manifest, manifestSeq);
    }

    private void checkpointAll() throws IOException {
        for (PackState p : packs.values()) {
            if (p.retired || p.degraded) {
                continue;
            }
            if (p.validEnd > p.checkpoint) {
                p.channel.force(true);
                p.checkpoint = p.validEnd;
                manifest.checkpoints.put(p.name, p.validEnd);
            }
        }
    }

    private PackState createPackFile() throws IOException {
        String name = packName(manifest.nextPackSeq++);
        FileChannel ch = FileChannel.open(dir.resolve(name),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
        PackState ps = new PackState(name, ch);
        packs.put(name, ps);
        return ps;
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("store is closed");
        }
    }

    private static void scanPack(PackState ps, ConcurrentHashMap<String, Location> index, List<String> warnings) throws IOException {
        FileChannel ch = ps.channel;
        long size = ch.size();
        long checkpoint = ps.checkpoint;
        long pos = 0;
        ByteBuffer hdr = ByteBuffer.allocate(FRAME_HEADER_BYTES);
        while (pos + FRAME_HEADER_BYTES <= size) {
            hdr.clear();
            if (!readFully(ch, hdr, pos)) {
                break;
            }
            hdr.flip();
            int magic = hdr.getInt();
            byte type = hdr.get();
            byte codec = hdr.get();
            byte version = hdr.get();
            byte flags = hdr.get();
            int keyLen = hdr.getInt();
            int rawLen = hdr.getInt();
            int storedLen = hdr.getInt();
            long timestamp = hdr.getLong();
            int payloadCrc = hdr.getInt();
            hdr.getInt(); // reserved
            int headerCrc = hdr.getInt();
            if (magic != FRAME_MAGIC || version != FRAME_VERSION) {
                break;
            }
            if (type != FRAME_PUT && type != FRAME_DELETE) {
                break;
            }
            if (keyLen <= 0 || keyLen > MAX_KEY_BYTES || storedLen < 0 || storedLen > MAX_STORED_BYTES
                    || rawLen < 0 || rawLen > Codecs.MAX_RAW_BYTES) {
                break;
            }
            long frameLen = (long) FRAME_HEADER_BYTES + keyLen + storedLen;
            if (pos + frameLen > size) {
                break;
            }
            if (ManifestManager.crc32c(hdr.array(), 0, 36) != headerCrc) {
                break;
            }
            boolean trusted = pos + frameLen <= checkpoint;
            if (!trusted && !verifyPayloadCrc(ch, pos + FRAME_HEADER_BYTES + keyLen, storedLen, payloadCrc)) {
                break;
            }
            ByteBuffer kb = ByteBuffer.allocate(keyLen);
            if (!readFully(ch, kb, pos + FRAME_HEADER_BYTES)) {
                break;
            }
            String key = new String(kb.array(), StandardCharsets.UTF_8);
            if (type == FRAME_PUT) {
                index.put(key, new Location(ps.name, pos, pos + FRAME_HEADER_BYTES + keyLen, (int) frameLen,
                        codec & 0xFF, rawLen, storedLen, timestamp, payloadCrc, flags & 0xFF));
            } else {
                index.remove(key);
            }
            pos += frameLen;
        }
        ps.validEnd = pos;
        if (pos < size) {
            if (pos >= checkpoint) {
                ch.truncate(pos);
                warnings.add(ps.name + ": dropped " + (size - pos) + " trailing byte(s) after the last valid frame");
            } else {
                ps.degraded = true;
                warnings.add(ps.name + ": corrupt frame at offset " + pos + " inside checkpoint " + checkpoint
                        + "; pack marked degraded, later data ignored until compaction");
            }
        }
    }

    private static boolean verifyPayloadCrc(FileChannel ch, long pos, int storedLen, int expectedCrc) throws IOException {
        CRC32C crc = new CRC32C();
        ByteBuffer buf = ByteBuffer.allocate(65536);
        long remaining = storedLen;
        long p = pos;
        while (remaining > 0) {
            buf.clear();
            buf.limit((int) Math.min(buf.capacity(), remaining));
            int n = ch.read(buf, p);
            if (n <= 0) {
                return false;
            }
            buf.flip();
            crc.update(buf);
            p += n;
            remaining -= n;
        }
        return (int) crc.getValue() == expectedCrc;
    }

    private static byte[] buildFrame(byte type, byte codec, int flags, byte[] keyBytes, int rawLen, byte[] payload, long timestamp, int payloadCrc) {
        int frameLen = FRAME_HEADER_BYTES + keyBytes.length + payload.length;
        ByteBuffer bb = ByteBuffer.allocate(frameLen);
        bb.putInt(FRAME_MAGIC);
        bb.put(type);
        bb.put(codec);
        bb.put((byte) FRAME_VERSION);
        bb.put((byte) flags);
        bb.putInt(keyBytes.length);
        bb.putInt(rawLen);
        bb.putInt(payload.length);
        bb.putLong(timestamp);
        bb.putInt(payloadCrc);
        bb.putInt(0);
        bb.putInt(ManifestManager.crc32c(bb.array(), 0, 36));
        bb.put(keyBytes);
        bb.put(payload);
        return bb.array();
    }

    private static boolean readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long p = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, p);
            if (n < 0) {
                return false;
            }
            p += n;
        }
        return true;
    }

    private static void writeFully(FileChannel ch, byte[] bytes, long pos) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        long p = pos;
        while (buf.hasRemaining()) {
            p += ch.write(buf, p);
        }
    }

    private long packFilesBytes() throws IOException {
        long total = 0;
        for (String name : listPackFiles(dir)) {
            try {
                total += Files.size(dir.resolve(name));
            } catch (IOException ignored) {
            }
        }
        return total;
    }

    private static List<String> listPackFiles(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return names;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "data-*.pack")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    names.add(p.getFileName().toString());
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    private static String packName(int seq) {
        return String.format("data-%06d.pack", seq);
    }

    private static int parsePackSeq(String name) {
        try {
            if (name.startsWith("data-") && name.endsWith(".pack")) {
                return Integer.parseInt(name.substring(5, name.length() - 5));
            }
        } catch (RuntimeException ignored) {
        }
        return 0;
    }
}
