package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.GameKey;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.util.function.BooleanSupplier;

import com.arcticlauncher.client.Lang;
/**
 * Zoom, Freelook, Snaplook and Fullbright. Adapters ask this
 * for the FOV factor, gamma and camera angles; keys are polled each tick.
 */
public final class Features {
	/** Gamma while Fullbright is on (vanilla's slider tops out at 1). */
	public static final double FULLBRIGHT_GAMMA = 16.0;
	private static final float MIN_FACTOR = 0.03f;
	private static final float MAX_FACTOR = 0.6f;
	/** How far zoom goes this time (the wheel changes it; back to normal on release). */
	private float factor = 0.25f;
	/** Mouse-to-degrees factor, as vanilla turns the player. */
	private static final double TURN_SCALE = 0.15;
	private static final float MAX_PITCH = 90f;
	private static final String UNBOUND = "key.keyboard.unknown";

	private final Platform platform;
	private final ClientConfig config;
	private final BooleanSupplier ownEmotePlaying;

	private boolean zooming;
	private float zoom;
	/** How far along zooming in (1) or out (0) is, in time: the curve turns it into {@link #zoom}. */
	private float zoomProgress;
	/** The zoom level on screen: eases to {@link #factor} when the wheel moves it. */
	private float shownFactor = 0.25f;
	private static final float SCROLL_EASE = 14f;
	/** The smooth camera setting from before zooming, restored after. */
	private boolean smoothCameraBefore;
	private boolean zoomSmoothApplied;
	private long lastFrame;

	private enum CameraView { SNAP_FRONT_DEFAULT, SNAP_FRONT_HOLD, SNAP_FRONT_TOGGLE, SNAP_BACK, FREELOOK, FREELOOK_TOGGLE, EMOTE }

	private boolean freelook;
	private int freelookMode;
	private boolean lookKeyWasDown;
	private boolean lookWaitForRelease;
	private Object lookPlayer;
	private Object lookWorld;
	private CameraView snapView;
	private boolean snapKeyWasDown;
	private boolean snapBackKeyWasDown;
	private boolean snapWaitForRelease;
	private int snapMode;
	private int snapSelectedView;
	/** The camera is in third person for your emote (see {@link #emoteView}). */
	private boolean emoteView;
	private CameraView cameraView;
	private int perspectiveAtTickStart;
	/** The server we last said bans Freelook (said once per server). */
	private String toldFreelookBanned;
	private float lookYaw;
	private float lookPitch;

	private boolean fullbrightKeyWasDown;
	private boolean streamerKeyWasDown;
	private boolean emoteKeyWasDown;
	private boolean playerMenuKeyWasDown;
	/** Held keys simulated by the self-test (no keyboard there). */
	private boolean simulatedZoom;
	private boolean simulatedLook;

	private final Combat combat = new Combat();
	private final CombatFx combatFx = new CombatFx();
	private final Toggle sprint = new Toggle(GameKey.SPRINT);
	private final Toggle sneak = new Toggle(GameKey.SNEAK);

	public Features(Platform platform, ClientConfig config) {
		this(platform, config, () -> ownEmotePlaying(platform));
	}

	Features(Platform platform, ClientConfig config, BooleanSupplier ownEmotePlaying) {
		this.platform = platform;
		this.config = config;
		this.ownEmotePlaying = ownEmotePlaying;
		this.factor = defaultFactor(config.zoomLevel);
		this.shownFactor = factor;
		this.freelookMode = config.freelookMode;
		this.snapMode = config.snaplookMode;
		this.snapSelectedView = config.snaplookView;
		combat.onHit(() -> combatFx.hit(config, platform));
	}

	/** 20 times a second during gameplay. */
	public void tick(boolean screenOpen) {
		if (platform.hasFeatures()) {
			sprint.tick(config.toggleSprint, screenOpen);
			sneak.tick(config.toggleSneak, screenOpen);
			combat.tick(platform.hurtTime());
			checkOtherZoom();
			platform.tntLabels(config.tntTimer);
			combatFx.tick(config, platform);
		}
		boolean inGame = !screenOpen && platform.hasFeatures();
		zooming = inGame && config.zoomEnabled && (simulatedZoom || down(config.zoomKey));
		if (!zooming || !config.zoomSmoothCamera) {
			restoreZoomSmoothCamera();
		} else if (!zoomSmoothApplied) {
			smoothCameraBefore = platform.smoothCamera();
			zoomSmoothApplied = true;
			if (!smoothCameraBefore) {
				platform.smoothCamera(true);
			}
		}
		boolean lookSupported = platform.freelookWorks();
		boolean wantLook = lookSupported && wantsFreelook(inGame && config.freelookEnabled);
		if (wantLook && !ServerRules.allowed(ServerRules.FREELOOK, platform.server())) {
			wantLook = false;
			String server = platform.server();
			if (!server.equals(toldFreelookBanned)) {
				toldFreelookBanned = server;
				com.arcticlauncher.client.notice.Notices.post(Lang.t("hud.freelook_is_off_here"), Lang.t("hud.this_servers_rules_dont_allow_it"));
			}
		}
		boolean wasFreelook = freelook;
		boolean wasEmoteView = emoteView;
		CameraView previousSnap = snapView;
		if (wantLook != freelook) {
			setFreelook(wantLook);
		}
		tickSnaplook(inGame && lookSupported && !freelook && config.snaplookEnabled);
		emoteView(screenOpen);
		CameraView view = activeCameraView();
		// Locked views start, update and end after vanilla handles F5 on both loaders.
		if (!locksPerspective(cameraView) && !locksPerspective(view)) {
			if (cameraView == CameraView.SNAP_FRONT_HOLD || view == CameraView.SNAP_FRONT_HOLD) {
				updateCamera(view);
			} else {
				// Preserve the original transitions for default Front Hold, Freelook and emotes.
				if (freelook != wasFreelook) {
					if (freelook && wasEmoteView) {
						platform.setThirdPerson(false);
						wasEmoteView = false;
					}
					platform.setThirdPerson(freelook);
				}
				if (snapView != previousSnap) {
					platform.setThirdPerson(snapView != null);
				}
				if (emoteView != wasEmoteView) {
					platform.setThirdPerson(emoteView);
				}
				cameraView = view;
			}
		}
		boolean fullbrightDown = inGame && down(config.fullbrightKey);
		if (fullbrightDown && !fullbrightKeyWasDown) {
			config.fullbright = !config.fullbright;
			config.save();
		}
		fullbrightKeyWasDown = fullbrightDown;
		com.arcticlauncher.client.menu.ToggleKeys.tick(platform, config, !inGame);
		com.arcticlauncher.client.menu.PackKeys.tick(platform, config, !inGame);
		boolean streamerDown = inGame && down(config.streamerKey);
		if (streamerDown && !streamerKeyWasDown) {
			config.streamerMode = !config.streamerMode;
			config.save();
			com.arcticlauncher.client.notice.Notices.post(
					config.streamerMode ? Lang.t("hud.streamer_mode_on") : Lang.t("hud.streamer_mode_off"),
					config.streamerMode ? Lang.t("hud.your_name_skin_and_the_server_are_hidden_on") : "");
		}
		streamerKeyWasDown = streamerDown;
		boolean emoteDown = !screenOpen && down(config.emoteKey);
		if (emoteDown && !emoteKeyWasDown) {
			platform.openPage(new com.arcticlauncher.client.menu.EmoteWheel(config.emoteWheelHold));
		}
		emoteKeyWasDown = emoteDown;
		// Only when the crosshair is on a player does the key open anything: aimed elsewhere it is
		// left alone, so a middle click still picks blocks. (On a player the game's pick does nothing.)
		// Track the physical key even with a screen up so Escape cannot reopen the same hold.
		boolean playerMenuDown = down(config.playerMenuKey);
		if (!screenOpen && config.playerMenu && playerMenuDown && !playerMenuKeyWasDown && platform.windowFocused()) {
			com.arcticlauncher.client.menu.PlayerMenu.open(platform, config.playerMenuKey);
		}
		playerMenuKeyWasDown = playerMenuDown;
	}

	private boolean down(String key) {
		return key != null && !UNBOUND.equals(key) && platform.isKeyDown(key);
	}

	private boolean physicallyHeld(String key, boolean down) {
		return down || (CapsLock.KEY.equals(key) && platform.physicalKeyDown(key));
	}

	/** The key that dismissed a screen may have gone down between gameplay polls. */
	public void screenClosed() {
		if (config.freelookMode == ClientConfig.FREELOOK_TOGGLE && platform.freelookWorks()) {
			lookKeyWasDown = physicallyHeld(config.freelookKey, down(config.freelookKey));
		}
	}

	private boolean wantsFreelook(boolean available) {
		// Keep sampling through menus, including Caps Lock while chat suppresses shortcuts.
		boolean keyDown = simulatedLook || down(config.freelookKey);
		boolean held = physicallyHeld(config.freelookKey, keyDown);
		boolean pressed = keyDown && !lookKeyWasDown;
		if (freelookMode != config.freelookMode) {
			freelookMode = config.freelookMode;
			lookWaitForRelease = freelook || !available || lookKeyWasDown;
		}
		lookKeyWasDown = held;
		lookWaitForRelease &= held;
		if (!available || lookWaitForRelease) {
			return false;
		}
		if (freelookMode != ClientConfig.FREELOOK_TOGGLE) {
			return keyDown;
		}
		return !platform.dead() && (pressed ? !freelook : freelook);
	}

	private void tickSnaplook(boolean available) {
		// Track physical keys while blocked so a press in a menu or during Freelook cannot toggle Snaplook later.
		boolean mainDown = down(config.snaplookKey);
		boolean backDown = down(config.snaplookBackKey);
		boolean mainHeld = physicallyHeld(config.snaplookKey, mainDown);
		boolean backHeld = physicallyHeld(config.snaplookBackKey, backDown);
		boolean mainPressed = mainDown && !snapKeyWasDown;
		boolean backPressed = backDown && !snapBackKeyWasDown;

		if (snapMode != config.snaplookMode || snapSelectedView != config.snaplookView) {
			snapMode = config.snaplookMode;
			snapSelectedView = config.snaplookView;
			// The settings screen may have already cleared the active view.
			snapWaitForRelease |= snapView != null || !available
					|| (mainHeld && snapKeyWasDown) || (backHeld && snapBackKeyWasDown);
			snapView = null;
		}
		snapKeyWasDown = mainHeld;
		snapBackKeyWasDown = backHeld;
		if (!mainHeld && !backHeld) {
			snapWaitForRelease = false;
		}
		if (!available || snapWaitForRelease) {
			snapView = null;
			return;
		}

		CameraView selected = CameraView.SNAP_BACK;
		if (snapSelectedView != ClientConfig.SNAPLOOK_BACK) {
			selected = snapMode == ClientConfig.SNAPLOOK_TOGGLE ? CameraView.SNAP_FRONT_TOGGLE
					: UNBOUND.equals(config.snaplookBackKey) ? CameraView.SNAP_FRONT_DEFAULT : CameraView.SNAP_FRONT_HOLD;
		}
		if (snapMode != ClientConfig.SNAPLOOK_TOGGLE) {
			snapView = backDown ? CameraView.SNAP_BACK : mainDown ? selected : null;
		} else if (mainPressed || backPressed) {
			CameraView pressed = backPressed ? CameraView.SNAP_BACK : selected;
			snapView = snapView == pressed ? null : pressed;
		}
	}

	private CameraView activeCameraView() {
		if (freelook) {
			return freelookMode == ClientConfig.FREELOOK_TOGGLE ? CameraView.FREELOOK_TOGGLE : CameraView.FREELOOK;
		}
		// A hold inherited from Toggle shares its saved perspective with the emote
		// until both end. A fresh default Front Hold still follows vanilla F5.
		if (snapView == CameraView.SNAP_FRONT_DEFAULT
				&& (cameraView == CameraView.FREELOOK_TOGGLE || cameraView == CameraView.SNAP_FRONT_HOLD)) {
			return CameraView.SNAP_FRONT_HOLD;
		}
		if (snapView != null) {
			return snapView;
		}
		return emoteView ? CameraView.EMOTE : null;
	}

	private static boolean locksPerspective(CameraView view) {
		return view == CameraView.SNAP_BACK || view == CameraView.SNAP_FRONT_TOGGLE || view == CameraView.FREELOOK_TOGGLE;
	}

	private static boolean frontSnaplook(CameraView view) {
		return view == CameraView.SNAP_FRONT_DEFAULT || view == CameraView.SNAP_FRONT_HOLD
				|| view == CameraView.SNAP_FRONT_TOGGLE;
	}

	private void updateCamera(CameraView view) {
		// Keep the original perspective until the last feature using third person releases it.
		if (view != cameraView || locksPerspective(view)) {
			if (view == null) {
				platform.setThirdPerson(false);
			} else {
				int restoreView = locksPerspective(view) ? perspectiveAtTickStart : platform.cameraPerspective();
				platform.holdThirdPerson(restoreView);
			}
			cameraView = view;
		}
	}

	/** Save the perspective before vanilla input, which runs before the Legacy gameplay hook. */
	public void beginCameraTick() {
		perspectiveAtTickStart = platform.cameraPerspective();
	}

	/** Finalize locked views after vanilla input, even when gameplay ticks have stopped. */
	public void finishCameraTick(boolean gameplay) {
		if (!gameplay) {
			if (freelook && freelookMode == ClientConfig.FREELOOK_TOGGLE) {
				setFreelook(false);
			}
			if (platform.freelookWorks()) {
				wantsFreelook(false);
			}
			if (snapView == CameraView.SNAP_FRONT_DEFAULT && frontSnaplook(cameraView)) {
				return; // Front Hold at its defaults follows the gameplay tick's lifetime.
			}
			tickSnaplook(false);
			if (frontSnaplook(cameraView) || cameraView == CameraView.SNAP_BACK || cameraView == CameraView.FREELOOK_TOGGLE) {
				// No gameplay tick is running to update the cached emote state.
				emoteView = false;
				updateCamera(null);
			}
		} else {
			// Fabric handles F5 and opens screens after tick(), Legacy before it. A controller
			// perspective tap also changes the vanilla view without a physical F5 press.
			if (freelook && freelookMode == ClientConfig.FREELOOK_TOGGLE && freelookInterrupted()) {
				setFreelook(false);
				updateCamera(null);
				return;
			}
			CameraView view = activeCameraView();
			if (locksPerspective(cameraView) || locksPerspective(view)) {
				updateCamera(view);
			}
		}
	}

	private boolean freelookInterrupted() {
		return !platform.noScreen() || platform.dead() || !config.freelookEnabled
				|| platform.cameraPlayer() != lookPlayer || platform.cameraWorld() != lookWorld
				|| (cameraView == CameraView.FREELOOK_TOGGLE && platform.cameraPerspective() != 1);
	}

	/**
	 * Third person while your own emote plays (once no screen is up, so the
	 * wheel's preview doesn't move the camera), and back when it ends.
	 */
	private void emoteView(boolean screenOpen) {
		boolean playing = config.emoteThirdPerson && platform.hasFeatures() && ownEmotePlaying.getAsBoolean();
		if (playing && !emoteView && !screenOpen && !freelook) {
			emoteView = true;
		} else if (!playing && emoteView) {
			emoteView = false;
		}
	}

	private static boolean ownEmotePlaying(Platform platform) {
		java.util.UUID me = platform.worldPlayerId();
		return me != null && com.arcticlauncher.client.ArcticClient.looks().cosmetics().playingFor(me) != null;
	}

	private void setFreelook(boolean on) {
		if (on) {
			double[] p = platform.position();
			if (p == null) {
				return;
			}
			// Freelook takes the camera over; the emote's view ends here.
			emoteView = false;
			lookYaw = (float) p[3];
			lookPitch = (float) p[4];
		}
		freelook = on;
		boolean toggled = on && freelookMode == ClientConfig.FREELOOK_TOGGLE;
		lookPlayer = toggled ? platform.cameraPlayer() : null;
		lookWorld = toggled ? platform.cameraWorld() : null;
	}

	/** For the self-test: act as if the Zoom/Freelook keys were held. */
	public void simulate(boolean zoom, boolean look) {
		simulatedZoom = zoom;
		simulatedLook = look;
	}

	public CombatFx combatFx() {
		return combatFx;
	}

	public Combat combat() {
		return combat;
	}

	/** "Sprinting (toggled)", "Sneaking (toggled)", or null. */
	public String movement() {
		if (sneak.on) {
			return Lang.t("hud.sneaking_toggled");
		}
		return sprint.on ? Lang.t("hud.sprinting_toggled") : null;
	}

	/** Press the key once to keep a control held; press again to let go. */
	private final class Toggle {
		private final GameKey key;
		private boolean wasDown;
		boolean on;

		Toggle(GameKey key) {
			this.key = key;
		}

		void tick(boolean enabled, boolean screenOpen) {
			if (!enabled) {
				if (on) {
					on = false;
					platform.setKeyDown(key, platform.physicalKeyDown(key));
				}
				return;
			}
			boolean down = !screenOpen && platform.physicalKeyDown(key);
			if (down && !wasDown) {
				on = !on;
			}
			wasDown = down;
			platform.setKeyDown(key, on || down);
		}
	}

	// ---- Zoom ------------------------------------------------------------------

	/** Multiply the field of view by this (eases in and out). */
	public float fovMultiplier() {
		long now = System.nanoTime();
		float dt = lastFrame == 0 ? 0f : Math.min(0.1f, (now - lastFrame) / 1e9f);
		lastFrame = now;
		float target = zooming ? 1f : 0f;
		float seconds = config.zoomDurationMs / 1000f;
		if (config.zoomAnimation == 0 || seconds <= 0f) {
			zoomProgress = target;
		} else {
			float step = dt / seconds;
			zoomProgress = zoomProgress < target ? Math.min(target, zoomProgress + step) : Math.max(target, zoomProgress - step);
		}
		zoom = curve(config.zoomAnimation, zoomProgress);
		if (!zooming && zoomProgress == 0f) {
			factor = defaultFactor(config.zoomLevel);
			shownFactor = factor;
		} else if (config.zoomSmoothScroll) {
			shownFactor += (factor - shownFactor) * (1f - (float) Math.exp(-dt * SCROLL_EASE));
		} else {
			shownFactor = factor;
		}
		return 1f - (1f - shownFactor) * zoom;
	}

	/** The view factor for a zoom strength of {@code magnification}x (4 = 0.25), within the zoom limits. */
	static float defaultFactor(float magnification) {
		if (!(magnification > 0f)) {
			return 0.25f;
		}
		return Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, 1f / magnification));
	}

	/** What one wheel notch multiplies the view by: 20 percent per notch is 0.8. */
	static float scrollStep(int percent) {
		return 1f - Math.max(ClientConfig.ZOOM_SCROLL_MIN, Math.min(ClientConfig.ZOOM_SCROLL_MAX, percent)) / 100f;
	}

	/** The zoom curve {@code kind} (an index of {@code ClientConfig.ZOOM_CURVES}) at {@code p} (0 to 1). */
	static float curve(int kind, float p) {
		p = Math.max(0f, Math.min(1f, p));
		switch (kind) {
			case 0:
				return p >= 0.5f ? 1f : 0f;
			case 2: {
				float inv = 1f - p;
				return 1f - inv * inv * inv;
			}
			case 3:
				return p < 0.5f ? 4f * p * p * p : 1f - (float) Math.pow(-2f * p + 2f, 3) / 2f;
			case 4:
				return p >= 1f ? 1f : 1f - (float) Math.pow(2.0, -10.0 * p);
			default:
				return p;
		}
	}

	/**
	 * Slower mouse while zoomed, by how much smaller things move on screen:
	 * the ratio of the zoomed and normal views' half-angle tangents (not the
	 * angles themselves, which turns too fast when zoomed far in).
	 */
	public double sensitivityMultiplier() {
		if (zoom <= 0f) {
			return 1.0;
		}
		double fov = Math.toRadians(Math.max(1.0, Math.min(170.0, platform.fovDegrees())));
		double zoomedFov = fov * (1.0 - (1.0 - shownFactor) * zoom);
		double zoomedTurn = Math.tan(zoomedFov / 2) / Math.tan(fov / 2);
		// The player's own setting, faded in with the zoom.
		return zoomedTurn * (1.0 + (config.zoomSensitivity / 100.0 - 1.0) * zoom);
	}

	/** Told once per game start: OptiFine's own zoom was switched off so the two do not stack. */
	private static boolean otherZoomChecked;

	/** OptiFine's zoom on the same key zooms too: with Arctic's zoom on, OptiFine's key is unbound (once). */
	private void checkOtherZoom() {
		if (otherZoomChecked || !config.zoomEnabled) {
			return;
		}
		otherZoomChecked = true;
		if (platform.disableOtherZoom()) {
			com.arcticlauncher.client.notice.Notices.post(Lang.t("hud.optifines_zoom_turned_off"),
					Lang.t("hud.arctics_zoom_uses_the_same_key_the_two_would"));
		}
	}

	/** End zoom when the client cannot tick gameplay (world transitions or replay watching). */
	public void stopZoom() {
		zooming = false;
		restoreZoomSmoothCamera();
	}

	/** Restore only a setting we captured, regardless of the current Smooth option. */
	private void restoreZoomSmoothCamera() {
		if (zoomSmoothApplied) {
			platform.smoothCamera(smoothCameraBefore);
			zoomSmoothApplied = false;
		}
	}

	/**
	 * The mouse wheel while playing: while zooming it zooms further in or
	 * out (and the hotbar doesn't scroll). True when used.
	 */
	public boolean scroll(double amount) {
		if (!zooming || amount == 0) {
			return false;
		}
		float step = scrollStep(config.zoomScrollPercent);
		float next = amount > 0 ? factor * step : factor / step;
		factor = Math.max(MIN_FACTOR, Math.min(MAX_FACTOR, next));
		return true;
	}

	// ---- Freelook --------------------------------------------------------------

	public boolean freelook() {
		return freelook || frontSnaplook(snapView);
	}

	/** Mouse movement while freelooking turns the camera, not the player. */
	public boolean turn(double dx, double dy) {
		if (!freelook) {
			return false;
		}
		if (config.freelookInvertHorizontal) {
			dx = -dx;
		}
		if (config.freelookInvertVertical) {
			dy = -dy;
		}
		lookYaw += (float) (dx * TURN_SCALE);
		lookPitch = Math.max(-MAX_PITCH, Math.min(MAX_PITCH, lookPitch + (float) (dy * TURN_SCALE)));
		return true;
	}

	public float lookYaw() {
		double[] p = frontSnaplook(snapView) ? platform.position() : null;
		return p != null ? (float) p[3] + 180f : lookYaw;
	}

	public float lookPitch() {
		double[] p = frontSnaplook(snapView) ? platform.position() : null;
		return p != null ? -(float) p[4] : lookPitch;
	}

	// ---- Fullbright ------------------------------------------------------------

	public boolean fullbright() {
		return config.fullbright;
	}
}
