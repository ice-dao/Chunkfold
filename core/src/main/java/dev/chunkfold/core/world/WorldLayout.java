package dev.chunkfold.core.world;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Naming and layout rules shared by converter, exporter, and the Fabric storage hook. */
public final class WorldLayout {
    public static final String[] KINDS = {"region", "entities", "poi"};
    public static final String STORE_DIR_NAME = "chunkfold";
    public static final String OVERWORLD = "minecraft:overworld";
    public static final String NETHER = "minecraft:the_nether";
    public static final String END = "minecraft:the_end";

    public record Dim(String name, String relDir) {
    }

    private WorldLayout() {
    }

    /** Dimension directories that currently exist under the world root. */
    public static List<Dim> existingDimensions(Path worldRoot) throws IOException {
        List<Dim> dims = new ArrayList<>();
        dims.add(new Dim(OVERWORLD, ""));
        if (Files.isDirectory(worldRoot.resolve("DIM-1"))) {
            dims.add(new Dim(NETHER, "DIM-1"));
        }
        if (Files.isDirectory(worldRoot.resolve("DIM1"))) {
            dims.add(new Dim(END, "DIM1"));
        }
        Path dimsDir = worldRoot.resolve("dimensions");
        if (Files.isDirectory(dimsDir)) {
            try (DirectoryStream<Path> namespaces = Files.newDirectoryStream(dimsDir)) {
                for (Path ns : namespaces) {
                    if (!Files.isDirectory(ns)) {
                        continue;
                    }
                    try (DirectoryStream<Path> ids = Files.newDirectoryStream(ns)) {
                        for (Path id : ids) {
                            if (Files.isDirectory(id)) {
                                String rel = "dimensions/" + ns.getFileName() + "/" + id.getFileName();
                                dims.add(new Dim(ns.getFileName() + ":" + id.getFileName(), rel));
                            }
                        }
                    }
                }
            }
        }
        return dims;
    }

    /** Resolves a dimension id ("minecraft:overworld", "minecraft:the_nether", "ns:path") to its directory under the world root. */
    public static Path dimDir(Path worldRoot, String dimName) {
        if (OVERWORLD.equals(dimName)) {
            return worldRoot;
        }
        if (NETHER.equals(dimName)) {
            return worldRoot.resolve("DIM-1");
        }
        if (END.equals(dimName)) {
            return worldRoot.resolve("DIM1");
        }
        int colon = dimName.indexOf(':');
        if (colon > 0 && colon < dimName.length() - 1) {
            return worldRoot.resolve("dimensions").resolve(dimName.substring(0, colon)).resolve(dimName.substring(colon + 1));
        }
        throw new IllegalArgumentException("unknown dimension id: " + dimName);
    }

    /** Region key: dim + "/" + kind + "/" + chunkX + "/" + chunkZ. dim itself may contain '/'. */
    public static String key(String dim, String kind, int chunkX, int chunkZ) {
        return dim + "/" + kind + "/" + chunkX + "/" + chunkZ;
    }

    public record ParsedKey(String dim, String kind, int x, int z) {
    }

    /** Parses keys produced by {@link #key}; returns null when the key does not match the expected shape. */
    public static ParsedKey parseKey(String key) {
        int zSlash = key.lastIndexOf('/');
        int xSlash = zSlash <= 0 ? -1 : key.lastIndexOf('/', zSlash - 1);
        int kSlash = xSlash <= 0 ? -1 : key.lastIndexOf('/', xSlash - 1);
        if (kSlash < 0) {
            return null;
        }
        String kind = key.substring(kSlash + 1, xSlash);
        if (!"region".equals(kind) && !"entities".equals(kind) && !"poi".equals(kind)) {
            return null;
        }
        try {
            int x = Integer.parseInt(key.substring(xSlash + 1, zSlash));
            int z = Integer.parseInt(key.substring(zSlash + 1));
            return new ParsedKey(key.substring(0, kSlash), kind, x, z);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** True for relative paths like "region", "DIM-1/poi", "dimensions/ns/id/entities" that hold chunk storage. */
    public static boolean isStorageRelPath(String rel) {
        String[] parts = rel.replace('\\', '/').split("/");
        if (parts.length == 1) {
            return isKind(parts[0]);
        }
        if (parts.length == 2 && ("DIM-1".equals(parts[0]) || "DIM1".equals(parts[0]))) {
            return isKind(parts[1]);
        }
        return parts.length == 4 && "dimensions".equals(parts[0]) && isKind(parts[3]);
    }

    public static boolean isKind(String s) {
        return "region".equals(s) || "entities".equals(s) || "poi".equals(s);
    }
}
