package dev.chunkfold.core.anvil;

import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RegionFiles {
    private static final Pattern COORDS = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

    private RegionFiles() {
    }

    /** Returns {regionX, regionZ} parsed from r.<x>.<z>.mca, or null if the name does not match. */
    public static int[] parseCoords(Path file) {
        Path name = file.getFileName();
        if (name == null) {
            return null;
        }
        Matcher m = COORDS.matcher(name.toString());
        if (!m.matches()) {
            return null;
        }
        return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
    }

    public static String fileName(int regionX, int regionZ) {
        return "r." + regionX + "." + regionZ + ".mca";
    }
}
