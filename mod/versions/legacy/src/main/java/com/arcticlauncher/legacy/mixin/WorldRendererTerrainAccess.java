package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What the panorama capture needs to know whether terrain meshing is still going on. */
@Mixin(WorldRenderer.class)
public interface WorldRendererTerrainAccess {
	@Accessor("chunksToRebuild")
	java.util.Set<?> arctic$chunksToRebuild();

	@Accessor("chunkBuilder")
	ChunkBuilder arctic$chunkBuilder();
}
//#else
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What the panorama capture needs to know whether terrain meshing is still going on (1.7.10 meshes on the client thread). */
@Mixin(WorldRenderer.class)
public interface WorldRendererTerrainAccess {
	/** The chunk sections waiting to be rebuilt (worldRenderersToUpdate). */
	@Accessor("field_1911")
	java.util.List<?> arctic$chunksToRebuild();
}
//#endif
