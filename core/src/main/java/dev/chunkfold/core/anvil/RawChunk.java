package dev.chunkfold.core.anvil;

/** One uncompressed chunk to be written into an Anvil region file. */
public record RawChunk(int localX, int localZ, int timestamp, byte[] nbt) {
}
