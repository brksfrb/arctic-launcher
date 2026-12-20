package com.arcticlauncher.legacy.mixin;
//#if MC < 1.8
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * What the panorama capture needs on 1.7.10 to know whether terrain meshing is still going on: the chunk renderers
 * waiting to be rebuilt (1.7.10 rebuilds them on the render thread, inside renderWorld; 1.8+ see
 * WorldRendererTerrainAccess).
 */
@Mixin(WorldRenderer.class)
public interface PanoramaTerrainLegacyAccess {
	@Accessor("field_1911")
	java.util.List<?> arctic$chunksToUpdate();
}
//#endif
