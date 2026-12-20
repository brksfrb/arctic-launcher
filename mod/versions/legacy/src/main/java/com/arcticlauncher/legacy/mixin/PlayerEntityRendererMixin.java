package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.legacy.LegacyCosmeticLayer;
import net.minecraft.client.render.entity.EntityRenderDispatcher;
import net.minecraft.client.render.entity.PlayerEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Players get Arctic's cosmetics layer. */
@Mixin(PlayerEntityRenderer.class)
abstract class PlayerEntityRendererMixin {
	// RETURN, not TAIL: Mixin 0.7 (Forge 1.8.9) refuses TAIL in a constructor.
	@Inject(method = "<init>(Lnet/minecraft/client/render/entity/EntityRenderDispatcher;Z)V", at = @At("RETURN"))
	private void arctic$cosmetics(EntityRenderDispatcher dispatcher, boolean slim, CallbackInfo ci) {
		// Through an invoker: a @Shadow of the inherited addFeature isn't found on the player
		// renderer at runtime, and the game didn't start.
		((LivingEntityFeatureAccess) this).arctic$addFeature(new LegacyCosmeticLayer((PlayerEntityRenderer) (Object) this));
	}
}
//#else
import com.arcticlauncher.legacy.LegacyCosmeticLayer;
import com.arcticlauncher.legacy.mc17.EmoteModel17;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.render.entity.PlayerEntityRenderer;
import net.minecraft.client.render.entity.model.BiPedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Players get Arctic's cosmetics on 1.7.10, which has no feature layers: they are drawn where the player
 * renderer draws what a player wears and holds ({@code method_1582}, in the model's space like a 1.8 layer).
 */
@Mixin(PlayerEntityRenderer.class)
abstract class PlayerEntityRendererMixin {
	private static final String EQUIPPED = "method_1582(Lnet/minecraft/client/network/AbstractClientPlayerEntity;F)V";

	/** The player model (the armor has its own two). */
	@Shadow
	private BiPedModel field_2133;

	@Unique
	private LegacyCosmeticLayer arctic$layer;

	@Inject(method = "<init>()V", at = @At("RETURN"))
	private void arctic$markModel(CallbackInfo ci) {
		((EmoteModel17) field_2133).arctic$markPlayer();
	}

	@Inject(method = EQUIPPED, at = @At("TAIL"))
	private void arctic$cosmetics(AbstractClientPlayerEntity player, float tickDelta, CallbackInfo ci) {
		if (arctic$layer == null) {
			arctic$layer = new LegacyCosmeticLayer(field_2133);
		}
		arctic$layer.render(player, 0f, 0f, tickDelta, 0f, 0f, 0f, 0.0625f);
	}

	/** What the hand holds follows an emote's bent forearm (1.8 does this in the model's setArmAngle). */
	@Inject(method = EQUIPPED, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/render/model/ModelPart;preRender(F)V", ordinal = 1,
			shift = At.Shift.AFTER))
	private void arctic$hand(AbstractClientPlayerEntity player, float tickDelta, CallbackInfo ci) {
		((EmoteModel17) field_2133).arctic$forearm(0.0625f);
	}
}
//#endif
