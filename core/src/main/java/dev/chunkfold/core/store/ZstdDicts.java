package dev.chunkfold.core.store;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A trained zstd dictionary shared by every frame written with codec {@link Codecs#ZSTD_DICT}. */
public final class ZstdDicts {
    private final byte[] bytes;
    private final ZstdDictDecompress decoder;
    private final Map<Integer, ZstdDictCompress> encoders = new ConcurrentHashMap<>();

    public ZstdDicts(byte[] bytes) {
        this.bytes = bytes.clone();
        this.decoder = new ZstdDictDecompress(this.bytes);
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public byte[] compress(byte[] raw, int level) {
        ZstdDictCompress enc = encoders.computeIfAbsent(level, l -> new ZstdDictCompress(bytes, l));
        return Zstd.compress(raw, enc);
    }

    public byte[] decompress(byte[] stored, int rawLen) {
        return Zstd.decompress(stored, decoder, rawLen);
    }
}
