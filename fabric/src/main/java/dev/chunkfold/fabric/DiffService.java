package dev.chunkfold.fabric;

import dev.chunkfold.core.sem.ChunkContent;
import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.store.ChunkStore;
import dev.chunkfold.core.world.GenFingerprint;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game terrain diffing (P4).
 *
 * ENABLE: for every stored full chunk not currently loaded, hide it from the store (probe
 * read returns null), let the game generate it from scratch, compare content hashes and
 * - equal: delete the record and keep only a regen marker (the chunk is gone from disk and
 *   will be regenerated on demand as long as the fingerprint matches);
 * - different: keep the stored record untouched; the generated in-memory copy can never be
 *   written back (probe write swallowing) and disappears on restart.
 * SEAL: regenerate every marked chunk and materialise it back as a full record, then clear
 * the diff flag. Run seal before changing versions/seed/datapacks/mods.
 *
 * Work is done a few chunks per server tick so generated chunks (UNKNOWN ticket, 1 tick
 * timeout) unload again and memory stays flat. Requires no players online; aborts if one joins.
 */
public final class DiffService {
    private static final int BATCH_PER_TICK = 4;

    private DiffService() {
    }

    private enum Mode {ENABLE, SEAL}

    private static final class Task {
        final String dimId;
        final int x;
        final int z;
        final String key;

        Task(String dimId, int x, int z, String key) {
            this.dimId = dimId;
            this.x = x;
            this.z = z;
            this.key = key;
        }
    }

    private static final class Job {
        final Mode mode;
        final Deque<Task> queue = new ArrayDeque<>();
        final Map<String, ServerLevel> levels = new HashMap<>();
        StoreSession session;
        long total;
        long processed;
        long marked;
        long mismatched;
        long skipped;
        long failed;

        Job(Mode mode) {
            this.mode = mode;
        }
    }

    private static volatile Job job;

    public static boolean busy() {
        return job != null;
    }

    /** Opaque platform part of the generator fingerprint: sorted mod ids and versions. */
    public static String platformExtra() {
        List<String> mods = new ArrayList<>();
        for (ModContainer c : FabricLoader.getInstance().getAllMods()) {
            mods.add(c.getMetadata().getId() + "@" + c.getMetadata().getVersion().getFriendlyString());
        }
        mods.sort(Comparator.naturalOrder());
        return "fabric:" + String.join(",", mods);
    }

    public static Path worldRoot(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    public static StoreSession session(MinecraftServer server) {
        Path root = worldRoot(server);
        if (!java.nio.file.Files.isRegularFile(root.resolve("chunkfold").resolve("manifest.cfold"))) {
            return null;
        }
        return StoreManager.forFolder(root.resolve("region"));
    }

    // ------------------------------------------------------------------ start

    /** Returns an error message, or null when the enable job started. */
    public static String startEnable(MinecraftServer server) {
        if (job != null) {
            return "a diff job is already running";
        }
        if (!server.getPlayerList().getPlayers().isEmpty()) {
            return "no players may be online while terrain diff runs; disconnect everyone first";
        }
        StoreSession session = session(server);
        if (session == null) {
            return "world is not converted";
        }
        try {
            Path root = worldRoot(server);
            GenFingerprint.Result fp = GenFingerprint.compute(root, platformExtra());
            Job j = new Job(Mode.ENABLE);
            j.session = session;
            for (ServerLevel level : server.getAllLevels()) {
                j.levels.put(level.dimension().location().toString(), level);
            }
            for (String key : session.store().keys()) {
                Task t = parseKey(key, j.levels);
                if (t != null) {
                    j.queue.add(t);
                }
            }
            session.store().enableDiff(fp.sha256());
            j.total = j.queue.size();
            job = j;
            ChunkfoldMod.LOGGER.info("chunkfold diff enable started: {} candidate chunks, fingerprint {}", j.total, fp.sha256());
            return null;
        } catch (Exception e) {
            ChunkfoldMod.LOGGER.error("chunkfold diff enable failed to start", e);
            return "diff enable failed: " + e.getMessage();
        }
    }

    /** Returns an error message, or null when the seal job started. */
    public static String startSeal(MinecraftServer server) {
        if (job != null) {
            return "a diff job is already running";
        }
        if (!server.getPlayerList().getPlayers().isEmpty()) {
            return "no players may be online while sealing; disconnect everyone first";
        }
        StoreSession session = session(server);
        if (session == null) {
            return "world is not converted";
        }
        try {
            Job j = new Job(Mode.SEAL);
            j.session = session;
            for (ServerLevel level : server.getAllLevels()) {
                j.levels.put(level.dimension().location().toString(), level);
            }
            for (String key : session.store().regenKeys()) {
                Task t = parseKey(key, j.levels);
                if (t != null) {
                    j.queue.add(t);
                }
            }
            j.total = j.queue.size();
            job = j;
            ChunkfoldMod.LOGGER.info("chunkfold diff seal started: {} regenerated chunks to materialise", j.total);
            return null;
        } catch (Exception e) {
            ChunkfoldMod.LOGGER.error("chunkfold diff seal failed to start", e);
            return "diff seal failed: " + e.getMessage();
        }
    }

    public static void cancel() {
        Job j = job;
        if (j != null) {
            j.queue.clear();
            job = null;
        }
    }

    private static Task parseKey(String key, Map<String, ServerLevel> levels) {
        if (key.startsWith(ChunkStore.REGEN_PREFIX) || key.startsWith(ChunkSem.BLOB_PREFIX)) {
            return null;
        }
        int s2 = key.lastIndexOf('/');
        if (s2 <= 0) {
            return null;
        }
        int s1 = key.lastIndexOf('/', s2 - 1);
        if (s1 <= 0) {
            return null;
        }
        int s0 = key.lastIndexOf('/', s1 - 1);
        if (s0 <= 0) {
            return null;
        }
        String kind = key.substring(s0 + 1, s1);
        if (!"region".equals(kind)) {
            return null;
        }
        String dimId = key.substring(0, s0);
        if (!levels.containsKey(dimId)) {
            return null;
        }
        try {
            int x = Integer.parseInt(key.substring(s1 + 1, s2));
            int z = Integer.parseInt(key.substring(s2 + 1));
            return new Task(dimId, x, z, key);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ tick loop

    public static void tick(MinecraftServer server) {
        Job j = job;
        if (j == null) {
            return;
        }
        if (!server.getPlayerList().getPlayers().isEmpty()) {
            finish(server, j, "aborted: a player joined the server");
            return;
        }
        int budget = BATCH_PER_TICK;
        while (budget-- > 0 && !j.queue.isEmpty()) {
            Task t = j.queue.poll();
            j.processed++;
            try {
                if (j.mode == Mode.ENABLE) {
                    processEnable(server, j, t);
                } else {
                    processSeal(server, j, t);
                }
            } catch (Throwable e) {
                j.failed++;
                if (j.failed <= 10) {
                    ChunkfoldMod.LOGGER.error("chunkfold diff: chunk {} failed: {}", t.key, e.toString());
                }
            }
        }
        if (j.processed > 0 && j.processed % 500 < BATCH_PER_TICK) {
            ChunkfoldMod.LOGGER.info("chunkfold diff {}: {}/{} processed, marked={}, mismatched={}, skipped={}, failed={}",
                    j.mode, j.processed, j.total, j.marked, j.mismatched, j.skipped, j.failed);
        }
        if (j.queue.isEmpty()) {
            finish(server, j, null);
        }
    }

    private static void processEnable(MinecraftServer server, Job j, Task t) throws IOException {
        ServerLevel level = j.levels.get(t.dimId);
        StoreSession session = j.session;
        ChunkStore store = session.store();
        if (level.getChunkSource().hasChunk(t.x, t.z)) {
            j.skipped++;
            return;
        }
        byte[] stored = store.get(t.key);
        if (stored == null) {
            j.skipped++;
            return;
        }
        if (!"minecraft:full".equals(ChunkContent.status(stored))) {
            j.skipped++;
            return;
        }
        String storedHash = ChunkContent.hash(stored);
        session.beginProbe(t.key);
        try {
            LevelChunk chunk = level.getChunk(t.x, t.z);
            byte[] generated = serialize(level, chunk);
            String generatedHash = ChunkContent.hash(generated);
            if (storedHash.equals(generatedHash)) {
                store.delete(t.key);
                store.markRegen(t.key, generatedHash, System.currentTimeMillis() / 1000L);
                session.endProbe(t.key);
                j.marked++;
            } else {
                // keep the stored original; block the generated copy from ever reaching disk
                session.setProbeHash(t.key, generatedHash);
                j.mismatched++;
            }
        } catch (Throwable e) {
            session.endProbe(t.key);
            throw e instanceof IOException io ? io : new IOException(e);
        }
    }

    private static void processSeal(MinecraftServer server, Job j, Task t) throws IOException {
        ServerLevel level = j.levels.get(t.dimId);
        StoreSession session = j.session;
        ChunkStore store = session.store();
        if (store.regenHash(t.key) == null) {
            j.skipped++;
            return;
        }
        String expected = store.regenHash(t.key);
        LevelChunk chunk = level.getChunk(t.x, t.z);
        byte[] generated = serialize(level, chunk);
        String actual = ChunkContent.hash(generated);
        if (!actual.equals(expected)) {
            ChunkfoldMod.LOGGER.warn("chunkfold diff seal: regenerated chunk {} differs from its marker (expected {} got {}); "
                    + "storing the regenerated content", t.key, expected, actual);
        }
        store.clearRegen(t.key);
        store.put(t.key, generated, System.currentTimeMillis() / 1000L);
        j.marked++;
    }

    private static void finish(MinecraftServer server, Job j, String abortReason) {
        job = null;
        try {
            j.session.store().flush();
            int remaining = j.session.store().regenCount();
            if (j.mode == Mode.SEAL && remaining == 0 && j.failed == 0) {
                j.session.store().disableDiff();
            }
            String summary = String.format(
                    "chunkfold diff %s %s: processed=%d/%d marked=%d mismatched=%d skipped=%d failed=%d, regen markers now=%d",
                    j.mode, abortReason == null ? "finished" : abortReason, j.processed, j.total, j.marked,
                    j.mismatched, j.skipped, j.failed, remaining);
            ChunkfoldMod.LOGGER.info(summary);
            server.sendSystemMessage(net.minecraft.network.chat.Component.literal("[chunkfold] " + summary));
            if (j.mode == Mode.ENABLE && j.mismatched > 0) {
                String warn = "chunkfold: " + j.mismatched + " chunk(s) differ from the generator and were kept as stored records; "
                        + "their generated copies exist in memory only and writes are blocked. Restart the server before playing.";
                ChunkfoldMod.LOGGER.warn(warn);
                server.sendSystemMessage(net.minecraft.network.chat.Component.literal("[chunkfold] " + warn));
            }
        } catch (Exception e) {
            ChunkfoldMod.LOGGER.error("chunkfold diff: finishing job failed", e);
        }
    }

    private static byte[] serialize(ServerLevel level, LevelChunk chunk) throws IOException {
        CompoundTag tag = ChunkSerializer.write(level, chunk);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        NbtIo.write(tag, new DataOutputStream(bos));
        return bos.toByteArray();
    }
}
