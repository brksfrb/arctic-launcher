package com.arcticlauncher.legacy.mixin;

//#if MC >= 1.12
import net.minecraft.client.gui.screen.RecipeBookScreen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RecipeBookScreen.class)
public interface RecipeBookSearchAccess {
	@Accessor("field_16052")
	TextFieldWidget arctic$searchBox();
}
//#endif
