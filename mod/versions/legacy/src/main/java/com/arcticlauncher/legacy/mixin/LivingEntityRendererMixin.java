package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.render.entity.LivingEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
//#if MC < 1.9
import net.minecraft.client.render.entity.feature.ArmorRenderer;
import net.minecraft.client.render.entity.feature.FeatureRenderer;
import org.spongepowered.asm.mixin.injection.Redirect;
//#endif

/**
 * Hit color: the tint on hurt mobs and players (red, green, blue of the overlay). With 1.7 Animations on
 * (1.8.9) armor takes that tint too, as it did in 1.7, where the hurt flash was drawn over the body and each armor
 * piece (not over the held item, which stays as it is in both versions).
 */
@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRendererMixin {
	private static final String PUT = "Ljava/nio/FloatBuffer;put(F)Ljava/nio/FloatBuffer;";

	@ModifyArg(method = "method_10252", at = @At(value = "INVOKE", target = PUT, ordinal = 0), require = 0)
	private float arctic$red(float value) {
		return channel(value, 16);
	}

	@ModifyArg(method = "method_10252", at = @At(value = "INVOKE", target = PUT, ordinal = 1), require = 0)
	private float arctic$green(float value) {
		return channel(value, 8);
	}

	@ModifyArg(method = "method_10252", at = @At(value = "INVOKE", target = PUT, ordinal = 2), require = 0)
	private float arctic$blue(float value) {
		return channel(value, 0);
	}

	private static float channel(float value, int shift) {
		int color = ArcticClient.config().hitColor;
		return color == 0 ? value : (color >> shift & 0xFF) / 255f;
	}

	//#if MC < 1.9
	/** The game tints a layer on a hurt wearer only if the layer says it mixes its textures; armor says no. */
	@Redirect(method = "renderFeatures", require = 0, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/render/entity/feature/FeatureRenderer;combineTextures()Z"))
	private boolean arctic$redArmor(FeatureRenderer<?> feature) {
		return feature.combineTextures() || (feature instanceof ArmorRenderer && ArcticClient.config().oldAnimations());
	}
	//#endif
}
//#else
import com.arcticlauncher.client.ArcticClient;
import net.minecraft.client.render.entity.LivingEntityRenderer;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Hit color on 1.7.10: the hurt flash is drawn over the body and then each armor piece with
 * {@code glColor4f(brightness, 0, 0, 0.4)} (the 4th and 5th color calls in {@code render}); the color takes
 * the chosen one, shaded by the same brightness.
 */
@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRendererMixin {
	private static final String RENDER = "render(Lnet/minecraft/entity/LivingEntity;DDDFF)V";
	private static final String COLOR = "Lorg/lwjgl/opengl/GL11;glColor4f(FFFF)V";

	@Redirect(method = RENDER, at = @At(value = "INVOKE", target = COLOR, ordinal = 3, remap = false))
	private void arctic$hurtBody(float red, float green, float blue, float alpha) {
		hurt(red, green, blue, alpha);
	}

	@Redirect(method = RENDER, at = @At(value = "INVOKE", target = COLOR, ordinal = 4, remap = false))
	private void arctic$hurtArmor(float red, float green, float blue, float alpha) {
		hurt(red, green, blue, alpha);
	}

	private static void hurt(float red, float green, float blue, float alpha) {
		int color = ArcticClient.config() == null ? 0 : ArcticClient.config().hitColor;
		if (color == 0) {
			GL11.glColor4f(red, green, blue, alpha);
			return;
		}
		GL11.glColor4f(red * (color >> 16 & 0xFF) / 255f, red * (color >> 8 & 0xFF) / 255f, red * (color & 0xFF) / 255f, alpha);
	}
}
//#endif
