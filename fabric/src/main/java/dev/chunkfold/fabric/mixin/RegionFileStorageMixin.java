package dev.chunkfold.fabric.mixin;

import dev.chunkfold.core.world.WorldLayout;
import dev.chunkfold.fabric.RegionStorageCacheAccess;
import dev.chunkfold.fabric.StorageRegistry;
import dev.chunkfold.fabric.StoreManager;
import dev.chunkfold.fabric.StoreSession;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Redirects all chunk storage I/O to the chunkfold store when the world has been
 * converted (&lt;world&gt;/chunkfold/manifest.cfold exists). Worlds without a store
 * keep using vanilla Anvil unchanged.
 */
@Mixin(RegionFileStorage.class)
public abstract class RegionFileStorageMixin implements RegionStorageCacheAccess {

    @Shadow
    @Final
    private Path folder;

    @Shadow
    @Final
    private Long2ObjectLinkedOpenHashMap<RegionFile> regionCache;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunkfold$register(CallbackInfo ci) {
        StorageRegistry.register((RegionFileStorage) (Object) this);
    }

    @Unique
    private StoreSession chunkfold$session() {
        return StoreManager.forFolder(this.folder);
    }

    @Unique
    private String chunkfold$key(ChunkPos pos) {
        String kind = this.folder.getFileName() == null ? "region" : this.folder.getFileName().toString();
        RegionFileStorage self = (RegionFileStorage) (Object) this;
        String dim = self.info().dimension().location().toString();
        return WorldLayout.key(dim, kind, pos.x, pos.z);
    }

    @Inject(method = "read", at = @At("HEAD"), cancellable = true)
    private void chunkfold$read(ChunkPos pos, CallbackInfoReturnable<CompoundTag> cir) throws IOException {
        StoreSession session = chunkfold$session();
        if (session == null) {
            return;
        }
        byte[] raw = session.get(chunkfold$key(pos));
        if (raw == null) {
            cir.setReturnValue(null);
            return;
        }
        cir.setReturnValue(NbtIo.read(new DataInputStream(new ByteArrayInputStream(raw))));
    }

    @Inject(method = "scanChunk", at = @At("HEAD"), cancellable = true)
    private void chunkfold$scanChunk(ChunkPos pos, StreamTagVisitor visitor, CallbackInfo ci) throws IOException {
        StoreSession session = chunkfold$session();
        if (session == null) {
            return;
        }
        byte[] raw = session.get(chunkfold$key(pos));
        if (raw != null) {
            NbtIo.parse(new DataInputStream(new ByteArrayInputStream(raw)), visitor, NbtAccounter.unlimitedHeap());
        }
        ci.cancel();
    }

    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void chunkfold$write(ChunkPos pos, CompoundTag tag, CallbackInfo ci) throws IOException {
        StoreSession session = chunkfold$session();
        if (session == null) {
            return;
        }
        String key = chunkfold$key(pos);
        if (tag == null) {
            session.delete(key);
        } else {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
            NbtIo.write(tag, new DataOutputStream(bos));
            session.put(key, bos.toByteArray(), System.currentTimeMillis() / 1000L);
        }
        ci.cancel();
    }

    @Inject(method = "flush", at = @At("HEAD"), cancellable = true)
    private void chunkfold$flush(CallbackInfo ci) throws IOException {
        StoreSession session = chunkfold$session();
        if (session == null) {
            return;
        }
        session.flush();
        ci.cancel();
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void chunkfold$close(CallbackInfo ci) throws IOException {
        StoreSession session = chunkfold$session();
        if (session == null) {
            return;
        }
        // The store is shared by all storages of the world and is closed on SERVER_STOPPED.
        session.flush();
        ci.cancel();
    }

    @Override
    public void chunkfold$dropCaches() throws IOException {
        try {
            for (RegionFile regionFile : this.regionCache.values()) {
                regionFile.close();
            }
        } finally {
            this.regionCache.clear();
        }
    }
}
