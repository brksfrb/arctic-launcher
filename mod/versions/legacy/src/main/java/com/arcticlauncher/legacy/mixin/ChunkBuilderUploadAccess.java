package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The terrain meshes finished on the worker threads and not yet uploaded to the GPU. */
@Mixin(ChunkBuilder.class)
public interface ChunkBuilderUploadAccess {
	@Accessor("uploadQueue")
	java.util.Queue<?> arctic$uploadQueue();
}
//#endif
