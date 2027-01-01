package dev.chunkfold.core.scan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ReportWriter {
    private ReportWriter() {
    }

    public static String toMarkdown(WorldScanner.Stats st, long epochMillis) {
        StringBuilder sb = new StringBuilder(16384);
        long folderFileBytes = 0;
        for (WorldScanner.FolderStats f : st.folders) {
            folderFileBytes += f.fileBytes;
        }
        sb.append("# chunkfold scan report\n\n");
        sb.append("- world: `").append(st.worldDir).append("`\n");
        sb.append("- version: ").append(st.versionName == null ? "?" : st.versionName)
                .append(" (DataVersion ").append(st.dataVersion == null ? "?" : st.dataVersion).append(")\n");
        sb.append("- scanned at: ").append(Instant.ofEpochMilli(epochMillis)).append("\n");
        sb.append("- storage files on disk: ").append(fmt(folderFileBytes))
                .append(", chunks: ").append(st.chunks)
                .append(", raw NBT: ").append(fmt(st.rawBytes))
                .append(", ratio: ").append(ratio(st.rawBytes, folderFileBytes)).append("\n");
        sb.append("- scan errors: ").append(st.errors).append("\n\n");

        sb.append("## Storage folders\n\n");
        sb.append("| dim | kind | files | file size | chunks | raw NBT | raw/file |\n");
        sb.append("|---|---|---:|---:|---:|---:|---:|\n");
        for (WorldScanner.FolderStats f : st.folders) {
            sb.append("| ").append(f.dim).append(" | ").append(f.kind).append(" | ").append(f.files)
                    .append(" | ").append(fmt(f.fileBytes)).append(" | ").append(f.chunks)
                    .append(" | ").append(fmt(f.rawBytes)).append(" | ").append(ratio(f.rawBytes, f.fileBytes)).append(" |\n");
        }
        sb.append("\n");

        sb.append("## Chunk facts\n\n");
        sb.append("- Status distribution: ").append(topMap(st.statusHist, 6)).append("\n");
        sb.append("- Chunk DataVersion: ").append(topMap(st.dataVersions, 4)).append("\n");
        sb.append("- Sections: ").append(st.sections)
                .append("; chunks with light arrays: ").append(st.chunksWithLight)
                .append(" (").append(pct(st.chunksWithLight, st.chunks)).append(")\n");
        sb.append("- Block entities: ").append(st.blockEntityCount).append(" in ").append(st.chunksWithBlockEntities)
                .append(" chunks; top: ").append(topMap(st.blockEntityIds, 10)).append("\n");
        sb.append("- Entities: ").append(st.entityCount).append(" in ").append(st.chunksWithEntities)
                .append(" chunks; top: ").append(topMap(st.entityIds, 10)).append("\n\n");

        sb.append("## Top-level chunk keys\n\n");
        sb.append("| key | chunks % | occurrences | raw size | share of raw NBT |\n");
        sb.append("|---|---:|---:|---:|---:|\n");
        for (Map.Entry<String, long[]> e : sortedFields(st, true, 25)) {
            appendRow(sb, e.getKey(), e.getValue(), st);
        }
        sb.append("\n");

        appendNested(sb, st, "### sections[] breakdown", "sections[]", 15);
        appendNested(sb, st, "### block_entities[] breakdown", "block_entities[]", 12);
        appendNested(sb, st, "### entities[] breakdown", "entities[]", 12);
        sb.append("Nested paths count bytes inside their parent, so their shares overlap; share is always of total raw NBT.\n\n");

        sb.append("## Other world entries (not chunk storage)\n\n");
        sb.append("| entry | size |\n|---|---:|\n");
        List<Map.Entry<String, Long>> others = new ArrayList<>();
        for (Map.Entry<String, Long> e : st.topLevelSizes.entrySet()) {
            if (!st.scannedTopLevel.contains(e.getKey())) {
                others.add(e);
            }
        }
        others.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Long> e : others) {
            sb.append("| ").append(e.getKey()).append(" | ").append(fmt(e.getValue())).append(" |\n");
        }
        sb.append("\n");

        if (!st.errorSamples.isEmpty()) {
            sb.append("## Error samples\n\n");
            for (String s : st.errorSamples) {
                sb.append("- ").append(s).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    public static String toJson(WorldScanner.Stats st) {
        StringBuilder sb = new StringBuilder(16384);
        sb.append("{\n");
        sb.append("  \"worldDir\": ").append(q(st.worldDir == null ? null : st.worldDir.toString())).append(",\n");
        sb.append("  \"versionName\": ").append(q(st.versionName)).append(",\n");
        sb.append("  \"dataVersion\": ").append(st.dataVersion == null ? "null" : st.dataVersion).append(",\n");
        sb.append("  \"chunks\": ").append(st.chunks).append(",\n");
        sb.append("  \"rawBytes\": ").append(st.rawBytes).append(",\n");
        sb.append("  \"errors\": ").append(st.errors).append(",\n");
        sb.append("  \"folders\": [\n");
        for (int i = 0; i < st.folders.size(); i++) {
            WorldScanner.FolderStats f = st.folders.get(i);
            sb.append("    {\"dim\": ").append(q(f.dim)).append(", \"kind\": ").append(q(f.kind))
                    .append(", \"files\": ").append(f.files).append(", \"fileBytes\": ").append(f.fileBytes)
                    .append(", \"chunks\": ").append(f.chunks).append(", \"rawBytes\": ").append(f.rawBytes)
                    .append(", \"errors\": ").append(f.errors).append("}").append(i + 1 < st.folders.size() ? "," : "").append("\n");
        }
        sb.append("  ],\n");
        sb.append("  \"fields\": [\n");
        List<Map.Entry<String, long[]>> sorted = sortedFields(st, false, Integer.MAX_VALUE);
        for (int i = 0; i < sorted.size(); i++) {
            Map.Entry<String, long[]> e = sorted.get(i);
            long[] v = e.getValue();
            sb.append("    {\"path\": ").append(q(e.getKey())).append(", \"bytes\": ").append(v[0])
                    .append(", \"occurrences\": ").append(v[1]).append(", \"chunks\": ").append(v[2]).append("}")
                    .append(i + 1 < sorted.size() ? "," : "").append("\n");
        }
        sb.append("  ],\n");
        sb.append("  \"blockEntityIds\": ").append(jsonMap(st.blockEntityIds)).append(",\n");
        sb.append("  \"entityIds\": ").append(jsonMap(st.entityIds)).append(",\n");
        sb.append("  \"otherEntries\": ").append(jsonMap(st.topLevelSizes)).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static void appendNested(StringBuilder sb, WorldScanner.Stats st, String title, String prefix, int limit) {
        sb.append(title).append("\n\n");
        sb.append("| path | chunks % | occurrences | raw size | share of raw NBT |\n");
        sb.append("|---|---:|---:|---:|---:|\n");
        int n = 0;
        for (Map.Entry<String, long[]> e : sortedFields(st, false, Integer.MAX_VALUE)) {
            if (!e.getKey().startsWith(prefix)) {
                continue;
            }
            appendRow(sb, e.getKey(), e.getValue(), st);
            if (++n >= limit) {
                break;
            }
        }
        sb.append("\n");
    }

    private static void appendRow(StringBuilder sb, String key, long[] v, WorldScanner.Stats st) {
        sb.append("| ").append(key).append(" | ").append(pct(v[2], st.chunks))
                .append(" | ").append(v[1]).append(" | ").append(fmt(v[0]))
                .append(" | ").append(pct(v[0], st.rawBytes)).append(" |\n");
    }

    private static List<Map.Entry<String, long[]>> sortedFields(WorldScanner.Stats st, boolean topLevelOnly, int limit) {
        List<Map.Entry<String, long[]>> list = new ArrayList<>();
        for (Map.Entry<String, long[]> e : st.fields.entrySet()) {
            if (topLevelOnly) {
                String k = e.getKey();
                if (k.indexOf('.') >= 0 || k.indexOf('[') >= 0) {
                    continue;
                }
            }
            list.add(e);
        }
        list.sort(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[0]).reversed());
        if (list.size() > limit) {
            return list.subList(0, limit);
        }
        return list;
    }

    private static String topMap(Map<String, Long> map, int limit) {
        List<Map.Entry<String, Long>> list = new ArrayList<>(map.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Map.Entry<String, Long> e : list) {
            if (n++ > 0) {
                sb.append(", ");
            }
            sb.append(e.getKey()).append("=").append(e.getValue());
            if (n >= limit) {
                break;
            }
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private static String jsonMap(Map<String, Long> map) {
        List<Map.Entry<String, Long>> list = new ArrayList<>(map.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder("{");
        int n = 0;
        for (Map.Entry<String, Long> e : list) {
            if (n > 0) {
                sb.append(", ");
            }
            sb.append(q(e.getKey())).append(": ").append(e.getValue());
            if (++n >= 40) {
                break;
            }
        }
        return sb.append("}").toString();
    }

    private static String q(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String fmt(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        double v = bytes;
        if (v >= 1024.0 * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.2f GB", v / (1024.0 * 1024 * 1024));
        }
        if (v >= 1024.0 * 1024) {
            return String.format(Locale.ROOT, "%.2f MB", v / (1024.0 * 1024));
        }
        if (v >= 1024.0) {
            return String.format(Locale.ROOT, "%.2f KB", v / 1024.0);
        }
        return bytes + " B";
    }

    private static String pct(double part, double total) {
        if (total <= 0) {
            return "0.0%";
        }
        return String.format(Locale.ROOT, "%.1f%%", part * 100.0 / total);
    }

    private static String ratio(long raw, long file) {
        if (file <= 0) {
            return "-";
        }
        return String.format(Locale.ROOT, "%.1fx", raw / (double) file);
    }
}
