package dev.chunkfold.fabric;

import dev.chunkfold.core.sem.ChunkSem;
import dev.chunkfold.core.world.GenFingerprint;
import dev.chunkfold.core.world.WorldLayout;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;

public final class ChunkfoldMod implements ModInitializer {
    public static final String MOD_ID = "chunkfold";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        ChunkfoldConfig.get();
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> ChunkfoldCommands.register(dispatcher));

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            Path root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path storeDir = root.resolve(WorldLayout.STORE_DIR_NAME);
            if (!Files.isRegularFile(storeDir.resolve("manifest.cfold"))) {
                return;
            }
            StoreSession session = StoreManager.forFolder(root.resolve("region"));
            if (session == null) {
                return;
            }
            int flags = session.store().config().flags();
            if ((flags & ChunkSem.DIFF_TERRAIN) == 0) {
                return;
            }
            try {
                GenFingerprint.Check c = GenFingerprint.check(session.store(), root, DiffService.platformExtra());
                if (!c.match()) {
                    String msg = "chunkfold: generator fingerprint mismatch; the world has " + session.store().regenCount()
                            + " chunk(s) stored as regen markers only. Stored=" + c.stored() + " current=" + c.current()
                            + ". Restore the conversion-time seed/version/datapacks/mods, start the server and run "
                            + "/chunkfold diff seal before upgrading. Refusing to start to prevent terrain loss.";
                    LOGGER.error(msg);
                    throw new IllegalStateException(msg);
                }
                LOGGER.info("chunkfold: terrain diff active, fingerprint matches ({} markers)", session.store().regenCount());
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                String msg = "chunkfold: terrain diff fingerprint check failed: " + e.getMessage()
                        + "; refusing to start to prevent terrain loss";
                LOGGER.error(msg, e);
                throw new IllegalStateException(msg, e);
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(DiffService::tick);

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Path root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            if (Files.isRegularFile(root.resolve(WorldLayout.STORE_DIR_NAME).resolve("manifest.cfold"))) {
                LOGGER.info("chunkfold: world {} uses the chunkfold store", root);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            DiffService.cancel();
            StoreManager.closeAll();
        });
    }
}
