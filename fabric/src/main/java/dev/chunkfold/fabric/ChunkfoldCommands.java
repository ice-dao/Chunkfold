package dev.chunkfold.fabric;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import dev.chunkfold.core.sem.ChunkSem;
import net.minecraft.network.chat.Component;
import dev.chunkfold.core.store.StoreStats;
import dev.chunkfold.core.store.StoreVerifier;
import dev.chunkfold.core.store.Codecs;
import dev.chunkfold.core.world.GenFingerprint;
import dev.chunkfold.core.world.WorldConverter;
import dev.chunkfold.core.world.WorldExporter;
import dev.chunkfold.core.world.WorldLayout;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

public final class ChunkfoldCommands {
    private ChunkfoldCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("chunkfold")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("status").executes(ChunkfoldCommands::status))
                .then(Commands.literal("convert").executes(ChunkfoldCommands::convert))
                .then(Commands.literal("export").executes(ChunkfoldCommands::export))
                .then(Commands.literal("verify").executes(ChunkfoldCommands::verify))
                .then(Commands.literal("diff")
                        .then(Commands.literal("status").executes(ChunkfoldCommands::diffStatus))
                        .then(Commands.literal("enable").executes(ChunkfoldCommands::diffEnable))
                        .then(Commands.literal("seal").executes(ChunkfoldCommands::diffSeal))));
    }

    private static void reply(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal("[chunkfold] " + message), true);
    }

    private static Path worldRoot(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    private static Path storeDir(Path root) {
        return root.resolve(WorldLayout.STORE_DIR_NAME);
    }

    private static boolean converted(Path root) {
        return Files.isRegularFile(storeDir(root).resolve("manifest.cfold"));
    }

    private static int status(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        Path root = worldRoot(source.getServer());
        Path store = storeDir(root);
        if (!converted(root)) {
            reply(source, "world is not converted yet (vanilla Anvil). Run /chunkfold convert. expected store dir: " + store);
            return 0;
        }
        StoreSession session = StoreManager.forFolder(root.resolve("region"));
        if (session == null) {
            reply(source, "store exists at " + store + " but failed to open; check the log");
            return 0;
        }
        try {
            StoreStats st = session.store().stats();
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT,
                    "store %s | live chunks=%d | packs=%d | files=%.2f MB | raw=%.2f MB | payload=%.2f MB | raw/files=%.2fx",
                    store, st.liveKeys(), st.packs(), st.packFileBytes() / 1048576.0, st.liveRawBytes() / 1048576.0,
                    st.livePayloadBytes() / 1048576.0,
                    st.packFileBytes() > 0 ? st.liveRawBytes() / (double) st.packFileBytes() : 0));
            reply(source, sb.toString());
            reply(source, "semantic flags: " + session.store().config().flags() + " ("
                    + ChunkSem.flagsName(session.store().config().flags()) + "), dictionary: "
                    + (session.store().hasDictionary() ? "yes" : "no"));
            for (Map.Entry<Integer, long[]> e : st.byCodec().entrySet()) {
                reply(source, String.format(Locale.ROOT, "codec %s: records=%d raw=%.2f MB payload=%.2f MB",
                        Codecs.name(e.getKey()), e.getValue()[0], e.getValue()[1] / 1048576.0, e.getValue()[2] / 1048576.0));
            }
            for (String w : session.store().warnings()) {
                reply(source, "warning: " + w);
            }
            return 1;
        } catch (IOException e) {
            reply(source, "stats failed: " + e.getMessage());
            return 0;
        }
    }

    private static int convert(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        Path root = worldRoot(server);
        if (converted(root)) {
            reply(source, "world is already converted");
            return 0;
        }
        if (Files.exists(storeDir(root))) {
            reply(source, "store dir already exists but has no manifest, remove it first: " + storeDir(root));
            return 0;
        }
        reply(source, "saving world and closing vanilla region caches...");
        server.saveEverything(false, true, true);
        StorageRegistry.dropAllCaches();
        reply(source, "converting world, the server is frozen while this runs...");
        try {
            ChunkfoldConfig cfg = ChunkfoldConfig.get();
            long t0 = System.currentTimeMillis();
            WorldConverter.Result r = WorldConverter.convert(root, cfg.storeConfig(), cfg.dictOptions(), null);
            StoreManager.activate(root);
            long totalMs = System.currentTimeMillis() - t0;
            reply(source, String.format(Locale.ROOT,
                    "converted %d records: raw %.2f MB -> store %.2f MB in %d ms",
                    r.records(), r.rawBytes() / 1048576.0, r.storeBytes() / 1048576.0, totalMs));
            reply(source, r.dictionaryTrained()
                    ? "dictionary: trained " + r.dictBytes() + " bytes from " + r.dictSamples() + " samples, store recompressed"
                    : "dictionary: " + r.dictionaryNote());
            reply(source, "original .mca files moved to " + r.backupDir());
            for (Map.Entry<String, long[]> e : r.perDimKind().entrySet()) {
                reply(source, String.format(Locale.ROOT, "  %s: records=%d raw=%.2f MB", e.getKey(), e.getValue()[0], e.getValue()[1] / 1048576.0));
            }
            return 1;
        } catch (Exception e) {
            ChunkfoldMod.LOGGER.error("chunkfold conversion failed", e);
            reply(source, "conversion failed, world left on vanilla files: " + e.getMessage());
            return 0;
        }
    }

    private static int export(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        Path root = worldRoot(server);
        if (!converted(root)) {
            reply(source, "world is not converted, nothing to export");
            return 0;
        }
        StoreSession session = StoreManager.forFolder(root.resolve("region"));
        if (session == null) {
            reply(source, "store failed to open; check the log");
            return 0;
        }
        server.saveEverything(false, true, true);
        StoreManager.flushAll();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        Path target = root.getParent().resolve(root.getFileName().toString() + "-export-" + stamp);
        reply(source, "exporting to " + target + " ...");
        try {
            WorldExporter.Result r = WorldExporter.export(root, target, null);
            reply(source, String.format(Locale.ROOT,
                    "exported %d chunks into %d region files, copied %d other files, raw %.2f MB, took %d ms",
                    r.chunks(), r.regions(), r.copiedFiles(), r.rawBytes() / 1048576.0, r.elapsedMs()));
            reply(source, "vanilla world folder: " + target);
            return 1;
        } catch (Exception e) {
            ChunkfoldMod.LOGGER.error("chunkfold export failed", e);
            reply(source, "export failed: " + e.getMessage());
            return 0;
        }
    }

    private static int diffStatus(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        Path root = worldRoot(server);
        if (!converted(root)) {
            reply(source, "world is not converted");
            return 0;
        }
        StoreSession session = StoreManager.forFolder(root.resolve("region"));
        if (session == null) {
            reply(source, "store failed to open; check the log");
            return 0;
        }
        try {
            int flags = session.store().config().flags();
            boolean enabled = (flags & ChunkSem.DIFF_TERRAIN) != 0;
            String stored = session.store().genFingerprint();
            GenFingerprint.Result cur = GenFingerprint.compute(root, DiffService.platformExtra());
            reply(source, "terrain diff: enabled=" + enabled + ", regen markers=" + session.store().regenCount()
                    + ", job=" + (DiffService.busy() ? "running" : "idle"));
            reply(source, "fingerprint stored:  " + (stored.isEmpty() ? "(none)" : stored));
            reply(source, "fingerprint current: " + cur.sha256());
            for (Map.Entry<String, String> e : cur.parts().entrySet()) {
                reply(source, "  " + e.getKey() + "=" + e.getValue());
            }
            boolean match = stored.equals(cur.sha256());
            reply(source, "fingerprint " + (enabled || !stored.isEmpty() ? (match ? "MATCH" : "MISMATCH") : "not used yet"));
            return 1;
        } catch (Exception e) {
            reply(source, "diff status failed: " + e.getMessage());
            return 0;
        }
    }

    private static int diffEnable(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        String err = DiffService.startEnable(source.getServer());
        if (err != null) {
            reply(source, err);
            return 0;
        }
        reply(source, "terrain diff enable started: chunks are regenerated off-line in small batches; "
                + "progress is logged and a summary is broadcast when done");
        return 1;
    }

    private static int diffSeal(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        String err = DiffService.startSeal(source.getServer());
        if (err != null) {
            reply(source, err);
            return 0;
        }
        reply(source, "terrain diff seal started: every regen marker is regenerated and written back as a full chunk record");
        return 1;
    }

    private static int verify(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        Path root = worldRoot(source.getServer());
        if (!converted(root)) {
            reply(source, "world is not converted, nothing to verify");
            return 0;
        }
        try {
            StoreVerifier.Report r = StoreVerifier.verify(storeDir(root));
            reply(source, String.format(Locale.ROOT,
                    "verify: packs=%d put=%d delete=%d bad=%d raw=%.2f MB payload=%.2f MB -> %s",
                    r.packs(), r.putFrames(), r.deleteFrames(), r.badFrames(), r.rawBytes() / 1048576.0,
                    r.payloadBytes() / 1048576.0, r.ok() ? "PASS" : "FAIL"));
            int shown = 0;
            for (String note : r.notes()) {
                if (shown++ >= 5) {
                    break;
                }
                reply(source, "  " + note);
            }
            return r.ok() ? 1 : 0;
        } catch (IOException e) {
            reply(source, "verify failed: " + e.getMessage());
            return 0;
        }
    }
}
