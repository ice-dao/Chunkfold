package dev.chunkfold.core.nbt;

import dev.chunkfold.core.nbt.Tag.CompoundTag;
import dev.chunkfold.core.nbt.Tag.ListTag;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Semantic hashing of NBT trees. Two trees are semantically equal when their
 * canonical encodings match: compound keys are sorted, list order is preserved,
 * numeric tag types are preserved (an IntTag never equals a LongTag).
 */
public final class NbtHash {

    private NbtHash() {
    }

    public static byte[] canonicalBytes(Tag tag) {
        NbtWriter.Buf b = new NbtWriter.Buf();
        writeCanonical(b, tag);
        return b.toArray();
    }

    public static String semanticHash(Tag tag) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] digest = md.digest(canonicalBytes(tag));
        return hex(digest);
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void writeCanonical(NbtWriter.Buf b, Tag tag) {
        switch (tag) {
            case Tag.CompoundTag c -> {
                List<String> keys = new ArrayList<>(c.entries().keySet());
                Collections.sort(keys);
                for (String k : keys) {
                    Tag v = c.entries().get(k);
                    b.u8(v.typeId());
                    NbtWriter.writeString(b, k);
                    writeCanonical(b, v);
                }
                b.u8(Tag.END);
            }
            case Tag.ListTag l -> {
                b.u8(l.elementType());
                b.i32(l.size());
                for (Tag e : l.items()) {
                    writeCanonical(b, e);
                }
            }
            default -> NbtWriter.writePayload(b, tag);
        }
    }
}
