package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.legacy.LegacyGlassResources;
import net.minecraft.resource.AbstractFileResourcePack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractFileResourcePack.class)
public interface GlassLegacyPackAccess extends LegacyGlassResources.FilePack {
	@Accessor("base") java.io.File arctic$root();
}
//#endif
