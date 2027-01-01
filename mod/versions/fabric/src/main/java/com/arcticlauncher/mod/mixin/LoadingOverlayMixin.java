//#if MC >= 1.18
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.loading.LoadingClock;
import com.arcticlauncher.mod.LoadingRun;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.apache.logging.log4j.LogManager;
//#if MC >= 1.21.11
import net.minecraft.util.Util;
//#else
import net.minecraft.Util;
//#endif
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 1.21.9
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//#endif

/**
 * Arctic's loading screen in place of the game's red one, at startup and while resource packs reload.
 *
 * <p>The game's drawing is replaced as a whole and for the overlay's whole life. It paints red in three ways
 * (a fill over the menu while it fades, clearing the window, and the clear color left behind for the title
 * screen to fade in over), so letting it run for even one frame, or fading out on a clock of its own, shows.
 *
 * <p>Mixin drops initializers here: every added field starts as 0, false or null and is set on first use.
 * With another mod's loading screen installed this is not applied (GlassRenderMixinPlugin).
 */
@Mixin(LoadingOverlay.class)
abstract class LoadingOverlayMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final private ReloadInstance reload;
	@Shadow @Final private boolean fadeIn;
	@Shadow private long fadeOutStart;
	@Shadow private long fadeInStart;
	//#if MC < 1.21.9
	@Shadow @Final private Consumer<Optional<Throwable>> onFinish;
	//#endif

	/** Decided at the first frame and kept: the setting cannot switch screens halfway. */
	@Unique private boolean arctic$decided;
	@Unique private LoadingRun arctic$run;
	/** Set when drawing the menu underneath threw: it is not drawn again for this overlay. */
	@Unique private boolean arctic$screenFailed;

	@Unique
	private boolean arctic$ours() {
		if (!arctic$decided) {
			arctic$decided = true;
			if (fadeIn && net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("rrls")) {
				arctic$run = null;
			} else {
				arctic$run = LoadingRun.begin();
			}
		}
		return arctic$run != null;
	}

	//#if MC >= 26.4
	@Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true)
	private void arctic$draw(GuiGraphicsExtractor graphics, CallbackInfo ci) {
		float partial = 0f;
		int mouseX = 0, mouseY = 0;
	//#elif MC >= 1.20
	@Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true)
	private void arctic$draw(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partial, CallbackInfo ci) {
	//#else
	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void arctic$draw(com.mojang.blaze3d.vertex.PoseStack graphics, int mouseX, int mouseY, float partial, CallbackInfo ci) {
	//#endif
		if (!arctic$ours()) {
			return;
		}
		//#if MC >= 1.20
		if (graphics == null || graphics.pose() == null) {
			return;
		}
		//#endif
		ci.cancel();
		long now = Util.getMillis();
		if (fadeIn && fadeInStart == -1L) {
			fadeInStart = now;
		}
		long sinceIn = fadeIn ? now - fadeInStart : -1L;
		//#if MC < 1.21.9
		arctic$finish(now, sinceIn);
		//#endif
		// Asked of the same clock value the fade is drawn with, so the last frame and the end agree.
		long sinceOut = fadeOutStart > -1L ? Math.max(0L, now - fadeOutStart) : -1L;
		if (!fadeIn && sinceOut < 0L) {
			arctic$run.clearColor();
		}
		if (!arctic$screenFailed && LoadingClock.screenBelow(fadeIn, sinceIn, sinceOut)) {
			boolean leaving = sinceOut >= 0L;
			arctic$screen(graphics, leaving ? 0 : mouseX, leaving ? 0 : mouseY, partial, leaving);
			//#if MC >= 1.21.6
			graphics.nextStratum();
			//#endif
		}
		if (LoadingClock.over(sinceOut)) {
			// This frame is the screen alone.
			//#if MC < 26.4
			arctic$leave();
			//#endif
			return;
		}
		//#if MC >= 1.20
		arctic$run.draw(graphics, reload.getActualProgress(), LoadingClock.alpha(fadeIn, sinceIn, sinceOut), sinceOut >= 0L);
		//#else
		arctic$run.draw(new com.arcticlauncher.mod.compat.GuiGraphics(graphics), reload.getActualProgress(),
				LoadingClock.alpha(fadeIn, sinceIn, sinceOut), sinceOut >= 0L);
		//#endif
	}

	/**
	 * The menu underneath, as the game draws it while its own overlay fades. Other mods' render hooks can
	 * throw while it is drawn (for example during their own reload wait); the first failure is logged once
	 * and the menu is not drawn again for this overlay, so the loading screen carries on and can finish.
	 */
	@Unique
	//#if MC >= 1.20
	private void arctic$screen(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partial, boolean leaving) {
	//#else
	private void arctic$screen(com.mojang.blaze3d.vertex.PoseStack graphics, int mouseX, int mouseY, float partial, boolean leaving) {
	//#endif
		try {
			arctic$screenBody(graphics, mouseX, mouseY, partial, leaving);
		} catch (Throwable e) {
			arctic$screenFailed = true;
			LogManager.getLogger("Arctic").error("Drawing the menu under the loading screen failed; not drawing it again", e);
		}
	}

	@Unique
	//#if MC >= 1.20
	private void arctic$screenBody(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partial, boolean leaving) {
	//#else
	private void arctic$screenBody(com.mojang.blaze3d.vertex.PoseStack graphics, int mouseX, int mouseY, float partial, boolean leaving) {
	//#endif
		//#if MC >= 26.2
		Screen screen = minecraft.gui.screen();
		//#else
		Screen screen = minecraft.screen;
		//#endif
		if (screen == null) {
			//#if MC >= 26.2
			minecraft.gui.hud.extractDeferredSubtitles();
			//#elif MC >= 26.1
			minecraft.gui.extractDeferredSubtitles();
			//#elif MC >= 1.21.9
			minecraft.gui.renderDeferredSubtitles();
			//#endif
			return;
		}
		//#if MC >= 26.4
		if (leaving) {
			graphics.extractWithoutMouse(() -> screen.extractRenderStateWithTooltipAndSubtitles(graphics));
		} else {
			screen.extractRenderStateWithTooltipAndSubtitles(graphics);
		}
		//#elif MC >= 26.1
		screen.extractRenderStateWithTooltipAndSubtitles(graphics, mouseX, mouseY, partial);
		//#elif MC >= 1.21.9
		screen.renderWithTooltipAndSubtitles(graphics, mouseX, mouseY, partial);
		//#elif MC >= 1.21.6
		screen.renderWithTooltip(graphics, mouseX, mouseY, partial);
		//#else
		screen.render(graphics, mouseX, mouseY, partial);
		//#endif
	}

	@Unique
	private void arctic$leave() {
		//#if MC >= 26.2
		minecraft.gui.setOverlay(null);
		//#else
		minecraft.setOverlay(null);
		//#endif
		arctic$run.end();
	}

	//#if MC >= 26.4
	/** 26.4 keeps the overlay's clocks here, and ends it here too: before drawing, not after. */
	@Inject(method = "update", at = @At("HEAD"), cancellable = true)
	private void arctic$update(net.minecraft.client.DeltaTracker delta, CallbackInfo ci) {
		if (!arctic$ours()) {
			return;
		}
		ci.cancel();
		long now = Util.getMillis();
		if (fadeIn && fadeInStart == -1L) {
			fadeInStart = now;
		}
		if (fadeOutStart > -1L && LoadingClock.over(now - fadeOutStart)) {
			arctic$leave();
		}
	}
	//#endif

	//#if MC >= 1.21.9
	/** The game finishes the load in tick(); it asks here first. */
	@Inject(method = "isReadyToFadeOut", at = @At("HEAD"), cancellable = true)
	private void arctic$ready(CallbackInfoReturnable<Boolean> cir) {
		if (!arctic$ours()) {
			return;
		}
		boolean started = !fadeIn || fadeInStart > -1L;
		cir.setReturnValue(started && arctic$run.mayLeave(fadeIn, Util.getMillis() - fadeInStart));
	}
	//#else
	/** Before 1.21.9 the game finishes the load while drawing, so it is done here: same steps, same order. */
	@Unique
	private void arctic$finish(long now, long sinceIn) {
		if (fadeOutStart != -1L || !reload.isDone() || !arctic$run.mayLeave(fadeIn, sinceIn)) {
			return;
		}
		try {
			reload.checkExceptions();
			onFinish.accept(Optional.empty());
		} catch (Throwable e) {
			onFinish.accept(Optional.of(e));
		}
		fadeOutStart = Util.getMillis();
		if (minecraft.screen != null) {
			minecraft.screen.init(minecraft, minecraft.getWindow().getGuiScaledWidth(), minecraft.getWindow().getGuiScaledHeight());
		}
	}
	//#endif
}
//#endif
