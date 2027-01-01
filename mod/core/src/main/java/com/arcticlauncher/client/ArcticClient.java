package com.arcticlauncher.client;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.config.Session;
import com.arcticlauncher.client.feature.Features;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.hud.Crosshair;
import com.arcticlauncher.client.hud.Hud;
import com.arcticlauncher.client.looks.Looks;
import com.arcticlauncher.client.menu.Menus;
import com.arcticlauncher.client.menu.TitleMenu;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Page;

/**
 * Arctic Client's entry point. Version adapters call {@link #init} once and
 * then forward game events here.
 */
public final class ArcticClient {
	public static final String DEFAULT_SERVER = "https://cosmetics.arcticlauncher.com";
	/** Overrides the Arctic server (for development). */
	public static final String SERVER_PROPERTY = "arctic.cosmetics.url";

	private static com.arcticlauncher.client.feature.PersistentChat persistentChat;

	public static com.arcticlauncher.client.feature.PersistentChat persistentChat() {
		return persistentChat;
	}

	private static Platform platform;
	private static ClientConfig config;
	private static Hud hud;
	private static Looks looks;
	private static Features features;
	private static com.arcticlauncher.client.social.Social social;
	private static com.arcticlauncher.client.voice.VoiceLink voice;
	private static com.arcticlauncher.client.waypoints.Waypoints waypoints;
	private static com.arcticlauncher.client.together.Duel duel;
	private static com.arcticlauncher.client.together.LanAuto lanAuto;
	private static com.arcticlauncher.client.servers.LauncherJoin launcherJoin;
	private static com.arcticlauncher.client.packs.PackIcons packIcons;
	private static com.arcticlauncher.client.feature.ScreenshotCopy screenshotCopy;
	private static com.arcticlauncher.client.packs.PackBrowser packs;
	private static com.arcticlauncher.client.packs.PackBrowser shaderBrowser;
	private static com.arcticlauncher.client.packs.ShaderPacks shaders;
	/** A duel request from the launcher counts for this long after launching. */
	private static final long DUEL_REQUEST_SECONDS = 180;
	private static boolean waypointKeyWasDown;
	/** The hit color last sent to the game (MIN_VALUE: not yet). */
	private static int appliedHitColor = Integer.MIN_VALUE;

	private ArcticClient() {}

	private static com.arcticlauncher.client.account.AccountSwitcher accounts;
	private static com.arcticlauncher.client.looks.LauncherSkins launcherSkins;

	public static void init(Platform p) {
		StartupTiming timing = new StartupTiming(p);
		CrashDiagnostics.start();
		// Certificate parsing is independent of local settings and HUD construction.
		java.util.concurrent.CompletableFuture<Void> trust = new java.util.concurrent.CompletableFuture<>();
		Thread trustWorker = new Thread(() -> {
			// ImageIO's streams cache through temp files by default; closing one took seconds on a player's
			// machine (crash #1057, antivirus). Every picture decoded here is small: keep them in memory.
			try { javax.imageio.ImageIO.setUseCache(false); } catch (Throwable ignored) { }
			try { com.arcticlauncher.client.looks.OsTrust.installDefault(); trust.complete(null); }
			catch (Throwable failure) { trust.completeExceptionally(failure); }
		}, "Arctic system certificates");
		trustWorker.setDaemon(true);
		trustWorker.start();
		platform = p;
		timing.step("diagnostics + trust worker"); // i18n-ignore: startup log label
		FreezeWatchdog.logTo(new java.util.function.Consumer<String>() {
			public void accept(String line) {
				p.log(true, line);
			}
		}, new java.util.function.Consumer<String>() {
			public void accept(String line) {
				p.log(false, line);
			}
		});
		com.arcticlauncher.client.config.RunningLock.hold(p.configDir());
		Session session = Session.read(p.configDir());
		// Before anything builds its text (the config's defaults, HUD widgets, menus).
		Lang.init(p, session.language);
		config = ClientConfig.load(p.configDir());
		persistentChat = new com.arcticlauncher.client.feature.PersistentChat(p.configDir());
		persistentChat.readAhead();
		applyLauncherStyle(session);
		if (com.arcticlauncher.client.feature.TitlePanorama.fromLauncher(config, session.titlePanorama, session.titlePanoramaSet)) {
			saveConfig();
		}
		applyLauncherProxy(session);
		waypoints = com.arcticlauncher.client.waypoints.Waypoints.load(p.configDir());
		timing.step("session + language + settings"); // i18n-ignore: startup log label
		hud = new Hud(config);
		features = new Features(p, config);
		timing.step("HUD + features"); // i18n-ignore: startup log label
		// Finish before starting any network service, preserving the default trust setup.
		trust.join();
		timing.step("trust wait"); // i18n-ignore: startup log label
		// Cosmetic files and textures named by their SHA-1 are kept between sessions (in the instance's .arctic folder).
		com.arcticlauncher.client.looks.AssetCache.init(new java.io.File(p.configDir().getAbsoluteFile().getParentFile(), ".arctic/cache/looks"));
		looks = new Looks(p, config, serverUrl(session), session.token);
		looks.shareServer(session.shareServer);
		looks.hiddenServers(session.hiddenServers);
		looks.start();
		social = new com.arcticlauncher.client.social.Social(p, looks);
		social.start();
		accounts = new com.arcticlauncher.client.account.AccountSwitcher(p, session.bridgePort, session.bridgeSecret,
				session.minecraftRefreshAt, session.arcticSignedIn);
		launcherSkins = new com.arcticlauncher.client.looks.LauncherSkins(p, session.bridgePort, session.bridgeSecret);
		voice = new com.arcticlauncher.client.voice.VoiceLink(p, session.bridgePort, session.bridgeSecret);
		voice.start();
		timing.step("looks + social + voice"); // i18n-ignore: startup log label
		packs = new com.arcticlauncher.client.packs.PackBrowser(p, p.configDir());
		shaders = new com.arcticlauncher.client.packs.ShaderPacks(p);
		shaderBrowser = new com.arcticlauncher.client.packs.PackBrowser(p, p.configDir(),
				com.arcticlauncher.client.packs.PackBrowser.Kind.SHADER, shaders);
		packIcons = new com.arcticlauncher.client.packs.PackIcons(p, session.bridgePort, session.bridgeSecret);
		screenshotCopy = new com.arcticlauncher.client.feature.ScreenshotCopy(session.bridgePort, session.bridgeSecret);
		com.arcticlauncher.client.feature.TitlePanorama.bridge(session.bridgePort, session.bridgeSecret);
		com.arcticlauncher.client.feature.NowPlaying.bridge(p, session.bridgePort, session.bridgeSecret);
		com.arcticlauncher.client.replay.Replays.init(p, session.bridgePort, session.bridgeSecret);
		com.arcticlauncher.client.together.TogetherLink together =
				new com.arcticlauncher.client.together.TogetherLink(session.bridgePort, session.bridgeSecret);
		launcherJoin = new com.arcticlauncher.client.servers.LauncherJoin(session.bridgePort, session.bridgeSecret, session.launchToken);
		launcherJoin.start();
		duel = new com.arcticlauncher.client.together.Duel(p, together, social);
		lanAuto = new com.arcticlauncher.client.together.LanAuto(p, together);
		// Asked for in the launcher just now (not on a later restart).
		long age = System.currentTimeMillis() / 1000 - session.duelAt;
		if (session.duelKit != null && age >= 0 && age < DUEL_REQUEST_SECONDS) {
			duel.startWhenReady(session.duelKit, session.duelFriend, session.duelFriendName);
		}
		long replayAge = System.currentTimeMillis() / 1000 - session.replayAt;
		if (session.replayFile != null && replayAge >= 0 && replayAge < DUEL_REQUEST_SECONDS) {
			com.arcticlauncher.client.replay.Replays.watchWhenReady(new java.io.File(session.replayFile));
		}
		timing.step("packs + replay + bridge"); // i18n-ignore: startup log label
		timing.done();
		p.log(false, "Arctic Client ready: style " + config.style + ", looks from " + looks.baseUrl());
	}

	/** A style (and Fancy) picked in the launcher wins once, until changed there again. */
	private static void applyLauncherStyle(Session session) {
		if (session.style != null && session.styleSet > config.styleFromLauncher) {
			config.style = Style.byId(session.style).id;
			if (session.fancy != null) {
				config.fancy = session.fancy;
			}
			config.styleFromLauncher = session.styleSet;
			saveConfig();
		}
	}

	/** Like the style: a proxy set in the launcher wins once, until changed there again. */
	private static void applyLauncherProxy(Session session) {
		if (session.proxy != null && session.proxySet > config.proxyFromLauncher) {
			config.proxy = session.proxy;
			config.proxyFromLauncher = session.proxySet;
			saveConfig();
		}
		proxyChanged();
	}

	/** The proxy settings changed: apply them to Arctic's and the game's traffic. */
	public static void proxyChanged() {
		com.arcticlauncher.client.looks.Http.useProxy(config.proxy.usable() ? config.proxy : null);
		platform.proxyChanged(config.proxy.usable() ? config.proxy : null);
	}

	private static String serverUrl(Session session) {
		String override = System.getProperty(SERVER_PROPERTY);
		if (override != null) {
			return override;
		}
		return session.url != null ? session.url : DEFAULT_SERVER;
	}

	public static Platform platform() {
		return platform;
	}

	/** Your launcher's skin library, to pick a skin in game. */
	public static com.arcticlauncher.client.looks.LauncherSkins launcherSkins() {
		return launcherSkins;
	}

	/** Switching accounts in game (through the launcher). */
	public static com.arcticlauncher.client.account.AccountSwitcher accounts() {
		return accounts;
	}

	public static ClientConfig config() {
		return config;
	}

	public static void saveConfig() {
		String error = config.save();
		if (error != null) {
			platform.log(true, "Could not save Arctic settings: " + error);
		}
	}

	public static Hud hud() {
		return hud;
	}

	private static final com.arcticlauncher.client.tiers.Tiers TIERS = new com.arcticlauncher.client.tiers.Tiers();

	/** Players' PvP tiers, for their names. */
	public static com.arcticlauncher.client.tiers.Tiers tiers() {
		return TIERS;
	}

	public static Looks looks() {
		return looks;
	}

	public static com.arcticlauncher.client.voice.VoiceLink voice() {
		return voice;
	}

	public static com.arcticlauncher.client.social.Social social() {
		return social;
	}

	public static Features features() {
		return features;
	}

	public static Style style() {
		Style base = Style.byId(config.style);
		return config != null && config.customAccent != 0 ? base.withAccent(config.customAccent) : base;
	}

	/** Restyle vanilla widgets and replace the title screen. */
	public static boolean restyles() {
		return style().restyles;
	}

	/** Style for restyled stock Minecraft buttons: the D4 chrome under Arctic, the chosen style otherwise. */
	public static Style buttonStyle() {
		Style s = style();
		if (s.isArctic()) {
			return config != null && config.customAccent != 0 ? Style.D4.withAccent(config.customAccent) : Style.D4;
		}
		return s;
	}

	// ---- Hooks for adapters ----------------------------------------------------

	private static final LauncherNotice LAUNCHER_NOTICE = new LauncherNotice(System.getProperty("arctic.launcher"));

	/** Draw the Arctic watermark in the foreground over open in-game menus when "Only in menus" is on. */
	public static void renderMenuWatermark(Gfx g) {
		if (config == null || !config.watermarkInMenus || hud == null || platform == null || !platform.inWorld() || platform.hudHidden()) {
			return;
		}
		for (com.arcticlauncher.client.hud.HudWidget w : hud.widgets()) {
			if ("watermark".equals(w.id)) {
				com.arcticlauncher.client.config.HudSlot slot = hud.slot(w);
				if (!slot.enabled) {
					return;
				}
				int[] r = hud.layout(g).get(w);
				if (r == null) {
					r = w.home(g);
				}
				if (r != null && r[2] > 0 && r[3] > 0) {
					com.arcticlauncher.client.gfx.Draw.fancy = config.fancy;
					hud.draw(g, style(), w, r, false);
				}
				return;
			}
		}
	}

	/** Draw notices above the title screen's own artwork and buttons. */
	public static void renderTitleNotices(Gfx g) {
		com.arcticlauncher.client.gfx.Draw.fancy = config.fancy;
		LAUNCHER_NOTICE.show(Notices::post);
		Notices.render(g, style());
	}

	/** Draw the HUD over the game (skip while F1 or F3 is up). */
	public static void renderHud(Gfx g) {
		com.arcticlauncher.client.gfx.Draw.fancy = config.fancy;
		com.arcticlauncher.client.replay.ReplayViewer replay = com.arcticlauncher.client.replay.Replays.viewer();
		if (replay != null) {
			// A replay shows its own controls, not your HUD.
			com.arcticlauncher.client.replay.ReplayHud.render(g, style(), replay, platform.hudHidden());
			if (replay.exporting() == null) {
				// Pop-ups would end up in the video.
				com.arcticlauncher.client.notice.Notices.render(g, style());
			}
			return;
		}
		if (platform.inWorld() && !platform.hudHidden()) {
			if (config.waypointsInWorld) {
				com.arcticlauncher.client.waypoints.WorldMarkers.render(g, style(), platform, waypoints.here(platform));
			}
			if (config.saturationBar) {
				com.arcticlauncher.client.hud.SaturationBar.render(g, platform);
			}
			if (features != null) {
				features.combatFx().render(g, config, platform);
			}
			hud.render(g, style(), false);
			if (com.arcticlauncher.client.replay.Replays.recording()) {
				String recording = Lang.t("mods.rec") + com.arcticlauncher.client.replay.Replays.recordingStatus();
				g.text(recording, 6, 6, 0xFFFF6767, true);
			}
		}
		if (platform.inWorld()) {
			// Quick Play can reach a world without drawing the title screen.
			LAUNCHER_NOTICE.show(Notices::post);
			if (!platform.hudHidden()) {
				drawVoice(g);
				PICKUPS.render(g, style());
			}
			com.arcticlauncher.client.notice.Notices.render(g, style());
		}
	}

	/** Who's talking (and whether you are), at the left edge. */
	private static void drawVoice(Gfx g) {
		if (voice == null || !voice.active()) {
			return;
		}
		Style s = style();
		int y = g.height() / 2 - 20;
		if (voice.sending()) {
			com.arcticlauncher.client.gfx.Draw.round(g, 4, y, 64, y + 12, 3, 0xC0000000 | (s.panel & 0xFFFFFF));
			g.text(Lang.t("mods.talking"), 8, y + 2, 0xFF86EFAC, false);
			y += 14;
		}
		for (String name : voice.speakingNames()) {
			int w = g.textWidth(name) + 18;
			com.arcticlauncher.client.gfx.Draw.round(g, 4, y, 4 + w, y + 12, 3, 0xC0000000 | (s.panel & 0xFFFFFF));
			g.text("♪ " + name, 8, y + 2, s.text, false);
			y += 14;
		}
	}

	/** Called only where vanilla would draw its normal crosshair sprite. */
	public static Crosshair.Aim dynamicCrosshair() {
		if (config == null || !config.crosshair.dynamic || !platform.hasFeatures()) return null;
		if (platform.hudHidden() || platform.cameraPerspective() != 0 || !platform.noScreen()) {
			return Crosshair.Aim.HIDDEN;
		}
		com.arcticlauncher.client.replay.ReplayViewer replay = com.arcticlauncher.client.replay.Replays.viewer();
		if (replay != null && replay.mode() != com.arcticlauncher.client.replay.ReplayViewer.Mode.FIRST_PERSON) {
			return Crosshair.Aim.HIDDEN;
		}
		Crosshair.Aim aim = platform.crosshairAim();
		return aim == null ? null : aim.filter(config.crosshair);
	}

	/** Draw the custom crosshair; false to let the game draw its own. */
	public static boolean renderCrosshair(Gfx g) {
		com.arcticlauncher.client.replay.ReplayViewer replay = com.arcticlauncher.client.replay.Replays.viewer();
		if (replay != null && replay.mode() != com.arcticlauncher.client.replay.ReplayViewer.Mode.FIRST_PERSON) {
			// Watching from a camera: no aim to show.
			return true;
		}
		if (config.rangeIndicator && platform.hasFeatures()) {
			com.arcticlauncher.client.hud.Crosshair.range(g);
		}
		if (!config.crosshair.enabled || !platform.hasFeatures()) {
			return false;
		}
		com.arcticlauncher.client.hud.Crosshair.render(g, config.crosshair, g.width() / 2, g.height() / 2);
		return true;
	}

	private static final com.arcticlauncher.client.feature.QuickMessages QUICK_MESSAGES =
			new com.arcticlauncher.client.feature.QuickMessages();
	private static final com.arcticlauncher.client.feature.DeathWatch DEATHS = new com.arcticlauncher.client.feature.DeathWatch();
	/** Where the time goes (servers, worlds, menus), for the launcher's Stats page. */
	private static final com.arcticlauncher.client.feature.PlaytimeLog PLAYTIME = new com.arcticlauncher.client.feature.PlaytimeLog();
	private static final com.arcticlauncher.client.feature.DurabilityWatch DURABILITY = new com.arcticlauncher.client.feature.DurabilityWatch();
	private static final com.arcticlauncher.client.feature.PickupFeed PICKUPS = new com.arcticlauncher.client.feature.PickupFeed();
	private static final com.arcticlauncher.client.feature.AutoGg AUTO_GG = new com.arcticlauncher.client.feature.AutoGg();
	private static final com.arcticlauncher.client.feature.AutoReplies AUTO_REPLIES = new com.arcticlauncher.client.feature.AutoReplies();

	/** Should this chat line be dropped (a muted player, a hidden word)? */
	public static boolean chatHidden(String text) {
		return com.arcticlauncher.client.feature.ChatMute.hidden(text, config);
	}

	/** You typed this (commands with their "/"): true when an Auto Respond command alias took it, so it must not be sent. */
	public static boolean typedAlias(String typed) {
		if (com.arcticlauncher.client.feature.MusicCommands.intercept(typed, config, platform)) {
			return true;
		}
		if (com.arcticlauncher.client.feature.TotemPopCounter.intercept(typed)) {
			return true;
		}
		return com.arcticlauncher.client.feature.AutoReplies.intercept(typed, config.autoReply, config.autoReplies, platform);
	}

	/** A chat line arrived (for Auto GG). */
	public static void chatLine(String text) {
		if (chatHidden(text)) {
			// Muted lines leave no trace: not in the history, the search, Auto GG or Auto Respond.
			return;
		}
		AUTO_GG.onChat(text, config.autoGg, config.autoGgMessage);
		AUTO_REPLIES.onChat(text, config.autoReply, config.autoReplies);
		String server = platform == null ? null : platform.server();
		CHAT_LOG.add(text, server == null || "Singleplayer".equals(server) ? "" : server);
	}

	private static final com.arcticlauncher.client.feature.ChatLog CHAT_LOG = new com.arcticlauncher.client.feature.ChatLog();

	/** Every chat line since the game started, for search and filters. */
	public static com.arcticlauncher.client.feature.ChatLog chatLog() {
		return CHAT_LOG;
	}

	private static final com.arcticlauncher.client.feature.Stopwatch STOPWATCH = new com.arcticlauncher.client.feature.Stopwatch();

	private static final com.arcticlauncher.client.feature.LightOverlay LIGHT_OVERLAY = new com.arcticlauncher.client.feature.LightOverlay();

	/** The Light Overlay's scan and mesh. */
	public static com.arcticlauncher.client.feature.LightOverlay lightOverlay() {
		return LIGHT_OVERLAY;
	}

	public static com.arcticlauncher.client.feature.Stopwatch stopwatch() {
		return STOPWATCH;
	}

	public static com.arcticlauncher.client.waypoints.Waypoints waypoints() {
		return waypoints;
	}

	/** The waypoint key drops one where you stand. */
	private static void dropWaypoint(boolean down) {
		if (down && !waypointKeyWasDown) {
			com.arcticlauncher.client.waypoints.Waypoint w = waypoints.add(platform, null);
			if (w != null) {
				com.arcticlauncher.client.notice.Notices.post(w.name + " added", w.x + " " + w.y + " " + w.z);
			}
		}
		waypointKeyWasDown = down;
	}

	/** Where you last died this session ("X Y Z"), or null. */
	public static String lastDeath() {
		return DEATHS.lastDeath();
	}

	/** Every client tick (20 a second). */
	public static com.arcticlauncher.client.feature.ScreenshotCopy screenshotCopy() {
		return screenshotCopy;
	}

	public static com.arcticlauncher.client.packs.PackIcons packIcons() {
		return packIcons;
	}

	public static com.arcticlauncher.client.packs.PackBrowser packs() {
		return packs;
	}

	public static com.arcticlauncher.client.packs.PackBrowser shaderBrowser() {
		return shaderBrowser;
	}

	public static com.arcticlauncher.client.packs.ShaderPacks shaders() {
		return shaders;
	}

	public static com.arcticlauncher.client.together.Duel duel() {
		return duel;
	}

	private static final com.arcticlauncher.client.controller.Controller CONTROLLER = new com.arcticlauncher.client.controller.Controller();
	private static long lastFrame;

	public static com.arcticlauncher.client.controller.Controller controller() {
		return CONTROLLER;
	}

	private static boolean screenOpen;

	/** Whether an in-game GUI/screen (inventory, chest, pause menu, etc.) is currently open. */
	public static boolean screenOpen() {
		return screenOpen;
	}

	/** Each frame, before it's drawn (the game thread). */
	public static void frame(boolean screenOpen) {
		ArcticClient.screenOpen = screenOpen;
		if (shaders != null) {
			shaders.frame();
		}
		com.arcticlauncher.client.gfx.RenderWork.drain();
		long now = System.nanoTime();
		double seconds = lastFrame == 0 ? 0 : (now - lastFrame) / 1e9;
		lastFrame = now;
		if (platform == null || config == null || com.arcticlauncher.client.replay.Replays.watching()) {
			return;
		}
		CONTROLLER.frame(platform, config.controller, seconds, screenOpen, platform.inWorld());
	}

	private static int lookPrefetchTicks;
	private static final java.util.Map<java.util.UUID, String> knownBuffer = new java.util.HashMap<java.util.UUID, String>();

	public static void tick(boolean screenOpen) {
		ArcticClient.screenOpen = screenOpen;
		com.arcticlauncher.client.menu.ModsBench.tick(platform);
		com.arcticlauncher.client.menu.MenuCustomizer.tick();
		if (Lang.follow() && hud != null) {
			// The widgets' names were worked out in the old language.
			hud = new Hud(config);
		}
		FreezeWatchdog.state(platform == null || platform.windowFocused(), platform != null && platform.inWorld(),
				platform == null ? "unknown" : platform.screenClassName());
		if (platform != null) com.arcticlauncher.client.net.MeasuredPing.tick(platform);
		com.arcticlauncher.client.feature.DynamicFps.tick(platform, screenOpen);
		com.arcticlauncher.client.replay.Replays.tick(screenOpen);
		// F1 can skip the HUD render hook, including while a screen is open.
		Notices.ageWhileHidden();
		// Gameplay ticks are skipped outside a world and while watching a replay.
		if (features != null && (!platform.inWorld() || com.arcticlauncher.client.replay.Replays.watching())) {
			features.stopZoom();
		}
		com.arcticlauncher.client.servers.DisconnectedPage.tick(platform);
		PLAYTIME.tick(platform);
		if (launcherJoin != null) {
			launcherJoin.tick(platform);
		}
		boolean watching = com.arcticlauncher.client.replay.Replays.watching();
		if (!platform.inWorld()) {
			com.arcticlauncher.client.serverapi.ServerApi.reset();
		}
		if (watching || !platform.inWorld()) {
			com.arcticlauncher.client.feature.TabBadge.reset();
			knownBuffer.clear();
			if (looks != null) looks.leftWorld();
		}
		if (watching) {
			return;
		}
		if (social != null) {
			social.tick();
		}
		if (duel != null) {
			duel.tick();
		}
		if (lanAuto != null && config.lanAuto && !duel.hosting()) {
			lanAuto.tick();
		}
		if (config.hitColor != appliedHitColor && platform.hitColorWorks()) {
			appliedHitColor = config.hitColor;
			platform.setHitColor(config.hitColor);
		}
		if (voice != null) {
			voice.tick(config.voiceKey, screenOpen);
		}
		if (platform.inWorld()) {
			// Looks of everyone on the server are fetched when the player list arrives, not when a name is first drawn.
			if (looks != null && ++lookPrefetchTicks >= 5) {
				lookPrefetchTicks = 0;
				looks.expect(platform.onlinePlayerIds());
				platform.knownPlayers(knownBuffer);
				looks.expectSlow(knownBuffer.keySet());
			}
			features.tick(screenOpen);
			stopEmoteWhenMoving();
			if (platform.hasFeatures()) {
				QUICK_MESSAGES.tick(platform, config.quickMessages, screenOpen);
			}
			if (DEATHS.tick(platform, config.deathNotice) && config.deathNotice) {
				waypoints.death(platform);
			}
			dropWaypoint(!screenOpen && platform.isKeyDown(config.waypointKey));
			if (config.durabilityWarning) {
				DURABILITY.tick(platform);
			}
			PICKUPS.tick(platform, screenOpen);
			com.arcticlauncher.client.feature.InventorySort.tick(platform);
			AUTO_GG.tick(platform);
			AUTO_REPLIES.tick(platform);
			com.arcticlauncher.client.servers.QuickJoin.tick(platform);
			STOPWATCH.tick(!screenOpen && platform.isKeyDown(config.stopwatchKey));
			com.arcticlauncher.client.feature.NowPlaying.tick(platform, config, screenOpen);
			LIGHT_OVERLAY.tick(platform, config, screenOpen);
			com.arcticlauncher.client.feature.HiresScreenshot.tick(platform, config, screenOpen);
		}
	}

	/** Called after vanilla has installed or dismissed a screen. */
	public static void screenChanged() {
		if (features != null && platform.noScreen()) {
			features.screenClosed();
		}
	}

	/** Before vanilla has processed its perspective key. */
	public static void beginCameraTick() {
		if (features != null) {
			features.beginCameraTick();
		}
	}

	/** After vanilla has processed its perspective key. */
	public static void finishCameraTick() {
		if (features != null) {
			features.finishCameraTick(platform.inWorld() && !com.arcticlauncher.client.replay.Replays.watching());
		}
	}

	/** Walking, jumping or sneaking ends your emote. */
	private static void stopEmoteWhenMoving() {
		java.util.UUID me = platform.worldPlayerId();
		if (me != null && looks.cosmetics().playingFor(me) != null && platform.localMoving()) {
			looks.playEmote(null);
		}
	}

	/** A mouse button went down while playing (no screen open). */
	public static void mousePressed(int button) {
		hud.cps().click(button);
	}

	/** A key went down with no screen open; true if Arctic used it. */
	public static boolean keyPressed(int key) {
		if (com.arcticlauncher.client.replay.Replays.watching()) {
			if (key == Keys.MENU) {
				return com.arcticlauncher.client.replay.Replays.key(Keys.ESCAPE);
			}
			return com.arcticlauncher.client.replay.Replays.key(key);
		}
		if (key == Keys.MENU && platform.inWorld()) {
			platform.openPage(Menus.home());
			return true;
		}
		return paletteKey(key);
	}

	/** The search shortcut (Ctrl+K unless rebound) opens the command palette. */
	private static boolean paletteKey(int key) {
		if (key != Keys.SEARCH || config == null || !config.commandPalette || !platform.hasFeatures()) {
			return false;
		}
		com.arcticlauncher.client.menu.CommandPalette.open();
		return true;
	}

	/**
	 * A key went down over one of Minecraft's own screens (not while typing);
	 * true if Arctic used it. The menu key opens the Arctic menu anywhere.
	 */
	public static boolean screenKeyPressed(int key) {
		if (key == Keys.MENU) {
			platform.openPage(Menus.home());
			return true;
		}
		return paletteKey(key);
	}

	/** A key in a chest or inventory screen (action: 0 release, 1 press, 2 repeat); true if Inventory Search used it. */
	public static boolean containerKey(int key, int action) {
		return platform != null && containerKey(key, action,
				platform.isKeyDown("key.keyboard.left.control") || platform.isKeyDown("key.keyboard.right.control"));
	}

	/** The same, with the Ctrl state given by the adapter. */
	public static boolean containerKey(int key, int action, boolean ctrl) {
		return config != null && com.arcticlauncher.client.feature.InventorySearch.key(config, key, action, ctrl);
	}

	/** A key went down in a chest or inventory screen: Client Sort starts if it is its key. */
	public static void containerSort() {
		if (config != null && platform != null) {
			com.arcticlauncher.client.feature.InventorySort.pressed(config, platform);
		}
	}

	/** A typed character in a chest or inventory screen; true if Inventory Search took it. */
	public static boolean containerChar(int codePoint) {
		return config != null && com.arcticlauncher.client.feature.InventorySearch.typed(config, codePoint);
	}

	/** The page that replaces Minecraft's title screen. */
	public static Page titleMenu() {
		return new TitleMenu();
	}

	/** What the Arctic button opens: the hub (Configure HUD, Mods, Replays, Friends...). */
	public static Page hub() {
		return Menus.hub();
	}

	/** The Arctic button's label: with the number of unread chats and new features, if any. */
	public static String hubLabel() {
		int n = config == null ? 0 : Menus.badge();
		return n > 0 ? Lang.t("mods.arctic") + (n > 9 ? "9+" : String.valueOf(n)) + ")" : "Arctic";
	}

	/** The menu key: the HUD screen in a world, the Mods menu elsewhere. */
	public static Page arcticMenu() {
		return Menus.home();
	}
}
