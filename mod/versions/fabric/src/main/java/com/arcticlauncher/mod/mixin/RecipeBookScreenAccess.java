package com.arcticlauncher.mod.mixin;

//#if MC >= 1.21.2
import net.minecraft.client.gui.screens.recipebook.RecipeBookComponent;
import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractRecipeBookScreen.class)
public interface RecipeBookScreenAccess {
	@Accessor("recipeBookComponent")
	RecipeBookComponent<?> arctic$recipeBook();
}
//#endif
