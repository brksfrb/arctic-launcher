//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.OldItemPose;
import net.minecraft.block.material.Material;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.particle.ParticleManager;
import net.minecraft.entity.effect.StatusEffect;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.player.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.UseAction;
import net.minecraft.util.hit.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1.7 swing while using, 1.8.9: in 1.7.10, holding attack on a block went on swinging the arm (and
 * chipping at the block) while you blocked, ate or drew a bow; 1.8 skips all of it while an item is in
 * use. Only the look is brought back: the arm swings and the block throws its chips on your screen.
 * Nothing is sent to the server (no swing, no digging), so the game plays exactly as 1.8.9 does.
 */
@Mixin(MinecraftClient.class)
abstract class OldUseSwingMixin {
	@Shadow
	private int attackCooldown;
	@Shadow
	public ClientPlayerEntity player;
	@Shadow
	public BlockHitResult result;
	@Shadow
	public ParticleManager particleManager;

	@Inject(method = "handleBlockBreaking", at = @At("HEAD"), require = 0)
	private void arctic$swingWhileUsing(boolean attackHeld, CallbackInfo ci) {
		ClientPlayerEntity me = player;
		BlockHitResult aim = result;
		if (!attackHeld || attackCooldown > 0 || me == null || me.world == null || !me.isUsingItem() || aim == null
				|| aim.type != BlockHitResult.Type.BLOCK) {
			return;
		}
		ItemStack stack = me.getMainHandStack();
		if (stack == null) {
			return;
		}
		ClientConfig config = ArcticClient.config();
		if (!(stack.getUseAction() == UseAction.BLOCK ? config.oldBlockHit : config.oldUseSwing)
				|| me.world.getBlockState(aim.getBlockPos()).getBlock().getMaterial() == Material.AIR) {
			return;
		}
		particleManager.addBlockBreakingParticles(aim.getBlockPos(), aim.direction);
		// LivingEntity.swingHand without ClientPlayerEntity's packet: a new swing once the last is half done,
		// by the swing's real length (Haste shortens it, Mining Fatigue stretches it).
		int duration = OldItemPose.swingTicks(level(me, StatusEffect.HASTE), level(me, StatusEffect.MINING_FATIGUE));
		if (OldItemPose.startsSwing(me.handSwinging, me.handSwingTicks, duration)) {
			me.handSwingTicks = -1;
			me.handSwinging = true;
		}
	}

	/** The level of an effect on the player (its amplifier + 1), 0 without it. */
	private static int level(ClientPlayerEntity me, StatusEffect effect) {
		StatusEffectInstance on = me.hasStatusEffect(effect) ? me.getEffectInstance(effect) : null;
		return on == null ? 0 : on.getAmplifier() + 1;
	}
}
//#endif
//#endif
