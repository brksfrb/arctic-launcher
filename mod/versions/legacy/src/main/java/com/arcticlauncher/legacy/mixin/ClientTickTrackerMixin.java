package com.arcticlauncher.legacy.mixin;
//#if MC >= 1.8
import com.arcticlauncher.client.replay.ReplayClock;
import com.arcticlauncher.client.replay.ReplayTicks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.ClientTickTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While a replay is open the game ticks by its clock (faster, slower, or exact steps
 * while exporting); otherwise Minecraft's own timing. These versions read the keyboard,
 * mouse and screens only inside a tick, so a paused or finished replay still ticks at
 * real time (with the world held still, see MinecraftClientReplayMixin).
 */
@Mixin(ClientTickTracker.class)
abstract class ClientTickTrackerMixin {
	@Shadow
	public int ticksThisFrame;
	@Shadow
	public float tickDelta;
	@Shadow
	public float lastFrameDuration;

	@Unique
	private final ReplayTicks arctic$ticks = new ReplayTicks();

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void arctic$replayClock(CallbackInfo ci) {
		long real = MinecraftClient.getTime();
		long now = ReplayClock.gameMillis(real);
		boolean active = ReplayClock.active();
		int ticks = arctic$ticks.advance(now, real, active, ReplayClock.frozen());
		if (!active || ticks < 0) {
			return;
		}
		lastFrameDuration = arctic$ticks.frameTicks();
		ticksThisFrame = ticks;
		tickDelta = arctic$ticks.partial();
		ci.cancel();
	}
}
//#endif
