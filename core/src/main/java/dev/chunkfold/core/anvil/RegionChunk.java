package dev.chunkfold.core.anvil;

/** One decoded chunk as stored inside an Anvil region file. */
public record RegionChunk(int localX, int localZ, int timestamp, int compressionType, byte[] nbt) {
}
