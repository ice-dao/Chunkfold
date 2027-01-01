package dev.chunkfold.core.store;

import java.util.Map;
import java.util.TreeMap;

/** In-memory view of the manifest; serialized as key=value lines. */
final class ManifestData {
    static final int FORMAT_VERSION = 1;

    int formatVersion = FORMAT_VERSION;
    String storeUuid = "";
    long createdEpochMs;
    String createdBy = "chunkfold-p1";
    StoreConfig config = StoreConfig.defaults();
    String activePack = "";
    int nextPackSeq = 1;
    /** SHA-256 hex of the zstd dictionary in dict.bin, empty when the store has no dictionary. */
    String dictSha = "";
    /** Generator fingerprint recorded when terrain diffing was enabled, empty otherwise. */
    String genFingerprint = "";
    final TreeMap<String, Long> checkpoints = new TreeMap<>();

    String serialize() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("formatVersion=").append(formatVersion).append('\n');
        sb.append("storeUuid=").append(storeUuid).append('\n');
        sb.append("createdEpochMs=").append(createdEpochMs).append('\n');
        sb.append("createdBy=").append(createdBy).append('\n');
        sb.append("packSizeTarget=").append(config.packSizeTarget()).append('\n');
        sb.append("defaultCodec=").append(config.defaultCodec()).append('\n');
        sb.append("defaultLevel=").append(config.defaultLevel()).append('\n');
        sb.append("coldCodec=").append(config.coldCodec()).append('\n');
        sb.append("coldLevel=").append(config.coldLevel()).append('\n');
        sb.append("flags=").append(config.flags()).append('\n');
        if (dictSha != null && !dictSha.isEmpty()) {
            sb.append("dictSha=").append(dictSha).append('\n');
        }
        if (genFingerprint != null && !genFingerprint.isEmpty()) {
            sb.append("genFingerprint=").append(genFingerprint).append('\n');
        }
        sb.append("activePack=").append(activePack).append('\n');
        sb.append("nextPackSeq=").append(nextPackSeq).append('\n');
        for (Map.Entry<String, Long> e : checkpoints.entrySet()) {
            sb.append("checkpoint.").append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString();
    }

    /** Returns null when required fields are missing or malformed. */
    static ManifestData parse(String text) {
        ManifestData m = new ManifestData();
        try {
            TreeMap<String, String> kv = new TreeMap<>();
            for (String line : text.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                kv.put(line.substring(0, eq), line.substring(eq + 1));
            }
            m.formatVersion = Integer.parseInt(req(kv, "formatVersion"));
            if (m.formatVersion != FORMAT_VERSION) {
                return null;
            }
            m.storeUuid = req(kv, "storeUuid");
            m.createdEpochMs = Long.parseLong(kv.getOrDefault("createdEpochMs", "0"));
            m.createdBy = kv.getOrDefault("createdBy", "chunkfold");
            StoreConfig def = StoreConfig.defaults();
            m.config = new StoreConfig(
                    Long.parseLong(kv.getOrDefault("packSizeTarget", String.valueOf(def.packSizeTarget()))),
                    Integer.parseInt(kv.getOrDefault("defaultCodec", String.valueOf(def.defaultCodec()))),
                    Integer.parseInt(kv.getOrDefault("defaultLevel", String.valueOf(def.defaultLevel()))),
                    Integer.parseInt(kv.getOrDefault("coldCodec", String.valueOf(def.coldCodec()))),
                    Integer.parseInt(kv.getOrDefault("coldLevel", String.valueOf(def.coldLevel()))),
                    Integer.parseInt(kv.getOrDefault("flags", String.valueOf(def.flags()))));
            m.dictSha = kv.getOrDefault("dictSha", "");
            m.genFingerprint = kv.getOrDefault("genFingerprint", "");
            m.activePack = kv.getOrDefault("activePack", "");
            m.nextPackSeq = Integer.parseInt(kv.getOrDefault("nextPackSeq", "1"));
            for (Map.Entry<String, String> e : kv.entrySet()) {
                if (e.getKey().startsWith("checkpoint.")) {
                    m.checkpoints.put(e.getKey().substring("checkpoint.".length()), Long.parseLong(e.getValue()));
                }
            }
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String req(Map<String, String> kv, String key) {
        String v = kv.get(key);
        if (v == null) {
            throw new IllegalArgumentException("missing " + key);
        }
        return v;
    }
}
