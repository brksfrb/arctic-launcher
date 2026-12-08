package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.9
//#if MC < 26.1
import com.arcticlauncher.mod.SmoothFont;
//#endif
import com.mojang.blaze3d.font.GlyphProvider;
import java.util.List;
import net.minecraft.client.gui.font.FontManager;
//#if MC >= 26.1
import net.minecraft.client.gui.font.FontOption;
//#endif
//#if MC >= 1.21.11
import net.minecraft.resources.Identifier;
//#else
import net.minecraft.resources.ResourceLocation;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * The default font gets the shared emote atlas; 1.21.9 - 1.21.11 also add Inter when enabled.
 */
@Mixin(FontManager.class)
abstract class SmoothFontManagerMixin {
	/**
	 * Only the default font is touched: the providers of every other font set (hundreds with many mods)
	 * pass through createFontSet unchanged, without a wrapper around the build of the set.
	 */
	//#if MC >= 1.21.11
	@ModifyVariable(method = "createFontSet", at = @At("HEAD"), argsOnly = true)
	private List<GlyphProvider.Conditional> arctic$inter(List<GlyphProvider.Conditional> providers, Identifier id) {
		//#if MC >= 26.1
		return "minecraft".equals(id.getNamespace()) && "default".equals(id.getPath()) ? com.arcticlauncher.mod.EmoteFont.prepend(providers,
				p -> new GlyphProvider.Conditional(p, FontOption.Filter.ALWAYS_PASS)) : providers;
		//#else
		return SmoothFont.isDefault(id) ? SmoothFont.withInter(providers) : providers;
		//#endif
	}
	//#else
	@ModifyVariable(method = "createFontSet", at = @At("HEAD"), argsOnly = true)
	private List<GlyphProvider.Conditional> arctic$inter(List<GlyphProvider.Conditional> providers, ResourceLocation id) {
		return SmoothFont.isDefault(id) ? SmoothFont.withInter(providers) : providers;
	}
	//#endif
}
//#endif
