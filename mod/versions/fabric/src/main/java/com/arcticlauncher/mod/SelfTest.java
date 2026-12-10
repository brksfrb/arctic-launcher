package com.arcticlauncher.mod;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.MenuAction;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.client.menu.Menus;
import com.arcticlauncher.client.menu.HudEditor;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
//#if MC >= 26.3
import net.minecraft.client.input.MouseButtonInfo;
//#endif

/**
 * Development check, only with {@code -Darctic.selftest=true}: loads the
 * mixin targets, waits for the player's look, then walks through the
 * Arctic screens taking a screenshot of each, and quits. Lets the client
 * be verified without clicking.
 */
final class SelfTest {
	private static final int STEP_SECONDS = 3;
	private static final String[] TARGETS = {
			"net.minecraft.client.player.AbstractClientPlayer",
			"net.minecraft.client.gui.screens.PauseScreen",
			"net.minecraft.client.gui.screens.TitleScreen",
			"net.minecraft.client.gui.components.AbstractSliderButton",
			"net.minecraft.client.gui.components.EditBox",
			"net.minecraft.client.gui.components.Checkbox",
			"net.minecraft.client.MouseHandler",
			"net.minecraft.client.KeyboardHandler",
			"net.minecraft.client.Camera",
			"net.minecraft.world.entity.Entity",
			//#if MC >= 26.3
			"net.minecraft.client.renderer.LightmapRenderStateExtractor",
			//#endif
	};

	private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "arctic-selftest");
		t.setDaemon(true);
		return t;
	});

	private SelfTest() {}

	static void maybeStart() {
		//#if DEV_SCENES
		//#if MC >= 1.21.9
		if ("hostban".equals(System.getProperty("arctic.selftest"))) {
			HostBanTest.start();
			return;
		}
		//#endif
		//#endif
		//#if DEV
		if ("hudcard".equals(System.getProperty("arctic.selftest"))) {
			HudCardTest.start();
			return;
		}
		if ("chat-history".equals(System.getProperty("arctic.selftest"))) {
			ChatHistoryProof.start();
			return;
		}
		if ("persistent-chat".equals(System.getProperty("arctic.selftest"))) {
			PersistentChatProof.start();
			return;
		}
		if ("stampwidth".equals(System.getProperty("arctic.selftest"))) {
			StampWidthTest.start();
			return;
		}
		if ("friendsvc".equals(System.getProperty("arctic.selftest"))) {
			FriendsVcTest.start();
			return;
		}
		if ("freezechat".equals(System.getProperty("arctic.selftest"))) {
			FreezeChatTest.start();
			return;
		}
		if ("chatcopy".equals(System.getProperty("arctic.selftest"))) {
			ChatCopyTest.start();
			return;
		}
		if ("chattranslate".equals(System.getProperty("arctic.selftest"))) {
			ChatTranslateTest.start();
			return;
		}

		//#endif
		//#if MC >= 1.21.11
		//#if DEV
		if ("nametagfont".equals(System.getProperty("arctic.selftest"))) {
			NametagFontTest.start();
			return;
		}
		//#endif
		//#if DEV
		if ("nametagsharp".equals(System.getProperty("arctic.selftest"))) {
			NametagSharpTest.start();
			return;
		}
		//#endif
		if ("nametagproof".equals(System.getProperty("arctic.selftest"))) {
			NametagProof.start();
			return;
		}
		//#endif
		//#if MC >= 1.19.4
		if ("title-compat".equals(System.getProperty("arctic.selftest"))) {
			TitleCompatTest.start();
			return;
		}
		//#endif
		if ("packs".equals(System.getProperty("arctic.selftest"))) {
			packsTour();
			return;
		}
		//#if MC >= 1.13
		if (ReplayTest.requested()) {
			ReplayTest.start();
			return;
		}
		//#else
		// No replays on this version yet: the replay test runs the world test.
		if ("replay".equals(System.getProperty("arctic.selftest"))) {
			WorldTest.start();
			return;
		}
		//#endif
		//#if DEV_SCENES
		//#if MC >= 1.21.11
		if ("ctmlines".equals(System.getProperty("arctic.selftest"))) {
			GlassLinesTest.startLines();
			return;
		}
		//#endif
		//#endif
		//#if DEV_SCENES
		//#if MC >= 1.21.11 && MC < 26.1
		if ("ctmborders".equals(System.getProperty("arctic.selftest"))) {
			GlassBordersTest.start();
			return;
		}
		if ("ctmframes".equals(System.getProperty("arctic.selftest"))) {
			GlassFramesTest.start();
			return;
		}
		//#endif
		//#endif
		if ("fogmatrix".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			//#if MC >= 1.21.5
			FogMatrixTest.start();
			//#endif
			//#endif
			return;
		}
		if ("fog".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			//#if MC >= 1.21.6
			FogTest.start();
			//#endif
			//#endif
			return;
		}
		if ("ctm".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			GlassCtmTest.start();
			//#endif
			return;
		}
		if ("lightoverlay".equals(System.getProperty("arctic.selftest"))) {
			//#if DEV_SCENES
			LightOverlayTest.start();
			//#endif
			return;
		}
		//#if DEV
		if (BadgeTest.requested()) {
			BadgeTest.start();
			return;
		}
		//#endif
		if (WorldTest.requested()) {
			WorldTest.start();
			return;
		}
		if (VisualsTest.requested()) {
			VisualsTest.start();
			return;
		}
		//#if MC >= 1.14
		if (SlotLockTest.requested()) {
			SlotLockTest.start();
			return;
		}
		//#endif
		//#if MC >= 1.19.4
		if (BoatRotationTest.requested()) {
			BoatRotationTest.start();
			return;
		}
		//#endif
		if (CombatTest.requested()) {
			CombatTest.start();
			return;
		}
		if (PromoTest.requested()) {
			PromoTest.start();
			return;
		}
		if (FitTest.requested()) {
			FitTest.start();
			return;
		}
		if (PadTest.requested()) {
			PadTest.start();
			return;
		}
		if (HotbarScrollCheck.requested()) {
			HotbarScrollCheck.start();
			return;
		}
		if ("panorama".equals(System.getProperty("arctic.selftest"))) {
			// A captured panorama behind the title screen (config titlePanorama), the Panorama card, then the usual background.
			long[] at = {14};
			java.util.function.BiConsumer<Long, Runnable> step = (secs, r) ->
					TIMER.schedule(() -> Minecraft.getInstance().execute(r), secs, TimeUnit.SECONDS);
			step.accept(at[0], () -> {
				ArcticMod.LOG.info("panoramatest: chosen {} showing {}", com.arcticlauncher.client.feature.TitlePanorama.chosen(),
						com.arcticlauncher.client.feature.TitlePanorama.showing());
				shot("panorama-title-a");
			});
			step.accept(at[0] + 5, () -> shot("panorama-title-b"));
			step.accept(at[0] + 7, () -> {
				Menus.select("panorama");
				Compat.setScreen(null);
				ArcticClient.platform().openPage(Menus.selected());
			});
			step.accept(at[0] + 12, () -> shot("panorama-card"));
			step.accept(at[0] + 14, () -> {
				// The card's "Export" (only shown when the game came from the launcher): asks the launcher's bridge.
				if (com.arcticlauncher.client.feature.TitlePanorama.launcherReachable()) {
					ArcticMod.LOG.info("panoramatest: asking the launcher to export {}", com.arcticlauncher.client.feature.TitlePanorama.chosen());
					com.arcticlauncher.client.feature.TitlePanorama.exportInLauncher(com.arcticlauncher.client.feature.TitlePanorama.chosen());
				}
				com.arcticlauncher.client.feature.TitlePanorama.reset();
				Compat.setScreen(new net.minecraft.client.gui.screens.TitleScreen());
			});
			step.accept(at[0] + 19, () -> {
				ArcticMod.LOG.info("panoramatest: after reset showing {}", com.arcticlauncher.client.feature.TitlePanorama.showing());
				shot("panorama-title-reset");
			});
			step.accept(at[0] + 22, () -> {
				ArcticMod.LOG.info("panoramatest: done");
				Minecraft.getInstance().stop();
			});
			return;
		}
		if ("cosmetics".equals(System.getProperty("arctic.selftest"))) {
			// The Cosmetics screen from the title screen (no world): each tab, then with things worn.
			final String[] tabs = System.getProperty("arctic.selftest.tabs", "skins,capes,head,back,legacy").split(",");
			long at = 14;
			for (final String tab : tabs) {
				TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
					Menus.selectCosmetics(tab);
					ArcticClient.platform().openPage(Menus.selected());
					ArcticMod.LOG.info("cosmeticstest: tab {}", tab);
				}), at, TimeUnit.SECONDS);
				TIMER.schedule(() -> Minecraft.getInstance().execute(() -> shot("cosmetics-" + tab)), at + 5, TimeUnit.SECONDS);
				at += 6;
			}
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				String wear = System.getProperty("arctic.selftest.wear", "");
				ArcticMod.LOG.info("cosmeticstest: in world {}, signed in {}, wearing {}", ArcticClient.platform().inWorld(), ArcticClient.looks().signedIn(), wear);
				if (!wear.isEmpty()) {
					ArcticClient.looks().apply(com.arcticlauncher.client.looks.LookEdit.cosmetics(java.util.Arrays.asList(wear.split(","))));
				}
				String cape = System.getProperty("arctic.selftest.cape");
				if (cape != null) {
					ArcticClient.looks().wearCape(cape);
				}
			}), at, TimeUnit.SECONDS);
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				com.arcticlauncher.client.looks.Looks.Failure failure = ArcticClient.looks().failure();
				ArcticMod.LOG.info("cosmeticstest: look {} failure {}", ArcticClient.looks().myLook() == null ? null : ArcticClient.looks().myLook().cosmetics,
						failure == null ? null : failure.message);
				shot("cosmetics-worn");
			}), at + 4, TimeUnit.SECONDS);
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				ArcticMod.LOG.info("cosmeticstest: done");
				Minecraft.getInstance().stop();
			}), at + 7, TimeUnit.SECONDS);
			return;
		}
		if ("duel".equals(System.getProperty("arctic.selftest"))) {
			// A duel through the launcher: world, kit, LAN, a play-together code.
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				ArcticMod.LOG.info("dueltest: available {}", ArcticClient.duel().available());
				ArcticClient.duel().start("uhc", null, null);
			}), 12, TimeUnit.SECONDS);
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				ArcticMod.LOG.info("dueltest: hosting {} code {}", ArcticClient.duel().hosting(), ArcticClient.duel().code());
				shot("duel");
				Menus.select("friends");
				ArcticClient.platform().openPage(Menus.selected());
			}), 60, TimeUnit.SECONDS);
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> shot("duel-menu")), 63, TimeUnit.SECONDS);
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				ArcticMod.LOG.info("dueltest: done");
				Minecraft.getInstance().stop();
			}), 66, TimeUnit.SECONDS);
			return;
		}
		if (!Boolean.getBoolean("arctic.selftest")) {
			return;
		}
		ArcticMod.LOG.info("selftest: scheduled");
		TIMER.schedule(SelfTest::loadTargets, 8, TimeUnit.SECONDS);
	}

	private static void loadTargets() {
		ClassLoader loader = SelfTest.class.getClassLoader();
		for (String name : TARGETS) {
			try {
				Class.forName(name, false, loader);
				ArcticMod.LOG.info("selftest: mixin target {} loaded", name);
			} catch (Throwable e) {
				ArcticMod.LOG.error("selftest: FAILED to load {}", name, e);
			}
		}
		switchAccountCheck();
		waitForLook(0);
	}

	/** Isolated pack-picker smoke test, run in CI with Fabric API and Iris installed. */
	private static void packsTour() {
		Runnable[] steps = {
				() -> {
					java.util.List<com.arcticlauncher.client.packs.PackInfo> visible = ArcticClient.platform().resourcePacks();
					int hidden = 0;
					//#if MC >= 1.16
					java.util.Collection<?> available = Minecraft.getInstance().getResourcePackRepository().getAvailablePacks();
					//#else
					java.util.Collection<?> available = Minecraft.getInstance().getResourcePackRepository().getAvailable();
					//#endif
					for (Object pack : available) {
						if (com.arcticlauncher.client.packs.PackVisibility.isHidden(pack)) hidden++;
					}
					if (Boolean.getBoolean("arctic.selftest.requireHidden") && hidden == 0) {
						throw new IllegalStateException("Test needs Fabric's hidden resource packs installed");
					}
					for (com.arcticlauncher.client.packs.PackInfo pack : visible) {
						if (pack.title.startsWith("Fabric Mod ")) {
							throw new IllegalStateException("Internal Fabric pack is visible: " + pack.id);
						}
					}
					ArcticMod.LOG.info("packstest: {} visible packs, {} hidden; Iris available={}", visible.size(), hidden, ArcticClient.shaders().available());
					java.util.List<String> enabled = new java.util.ArrayList<>();
					for (com.arcticlauncher.client.packs.PackInfo pack : visible) if (pack.enabled) enabled.add(pack.id);
					WorldStats.setPacks(enabled);
					Menus.selectPacks(false, "");
					ArcticClient.platform().openPage(Menus.selected());
					soon(() -> shot("packs-installed"));
				},
				() -> {
					Menus.selectPacks(true, "");
					ArcticClient.platform().openPage(Menus.selected());
				},
				() -> {
					if (ArcticClient.packs().results().isEmpty()) throw new IllegalStateException("Resource search returned no packs: " + ArcticClient.packs().status());
					shot("packs-browse");
					Menus.selectShaders(true, "");
					ArcticClient.platform().openPage(Menus.selected());
				},
				() -> {
					if (ArcticClient.shaderBrowser().results().isEmpty()) throw new IllegalStateException("Shader search returned no packs: " + ArcticClient.shaderBrowser().status());
					shot("shaders-browse");
					Menus.selectShaders(false, "");
					ArcticClient.platform().openPage(Menus.selected());
					soon(() -> shot("shaders-installed"));
					String fixture = System.getProperty("arctic.selftest.shader");
					if (fixture != null) {
						if (!ArcticClient.shaders().available()) throw new IllegalStateException("Iris is missing");
						ArcticClient.shaders().select(fixture);
					}
				},
				() -> {
					String fixture = System.getProperty("arctic.selftest.shader");
					if (fixture != null) {
						if (!fixture.equals(ArcticClient.shaders().active())) throw new IllegalStateException(ArcticClient.shaders().status());
						ArcticClient.shaders().select(null);
					}
				},
				() -> {
					if (ArcticClient.shaders().active() != null) throw new IllegalStateException("Shaders did not turn off");
					ArcticMod.LOG.info("packstest: passed");
					Minecraft.getInstance().stop();
				}
		};
		final java.util.concurrent.atomic.AtomicInteger reached = new java.util.concurrent.atomic.AtomicInteger();
		for (int i = 0; i < steps.length; i++) {
			final Runnable step = steps[i];
			final int number = i;
			TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
				try {
					reached.set(number + 1);
					step.run();
				} catch (Throwable e) {
					ArcticMod.LOG.error("packstest: FAILED", e);
					Minecraft.getInstance().stop();
				}
			}), 10L + i * 15L, TimeUnit.SECONDS);
		}
		// A stalled render thread never runs the steps above; say so instead of waiting for the outer timeout.
		TIMER.schedule(() -> {
			ArcticMod.LOG.error("packstest: FAILED the render thread ran {} of {} steps within {} s", reached.get(), steps.length, PACKS_DEADLINE_SECONDS);
			Runtime.getRuntime().halt(1);
		}, PACKS_DEADLINE_SECONDS, TimeUnit.SECONDS);
	}

	/** The last step starts at 85 s; the test must be over (and the game stopped) well before this. */
	private static final long PACKS_DEADLINE_SECONDS = 150L;

	/** Play as another (offline) account and back, as the account page and session renewal do. */
	private static void switchAccountCheck() {
		final UUID other = UUID.fromString("00000000-0000-4000-8000-00000000a7c1");
		java.util.concurrent.CompletableFuture<String> done = new java.util.concurrent.CompletableFuture<>();
		Minecraft.getInstance().execute(() -> {
			String name = ArcticClient.platform().playerName();
			UUID id = ArcticClient.platform().playerId();
			String problem = ArcticClient.platform().switchAccount("ArcticSwap", other, "0", null, false);
			String now = ArcticClient.platform().playerName();
			String back = ArcticClient.platform().switchAccount(name, id, "0", null, false);
			done.complete(problem != null ? problem : back != null ? back
					: "ArcticSwap".equals(now) && name.equals(ArcticClient.platform().playerName()) ? null : "the name didn't change (" + now + ")");
		});
		try {
			String problem = done.get(10, TimeUnit.SECONDS);
			if (problem == null) {
				ArcticMod.LOG.info("selftest: account switch ok");
			} else {
				ArcticMod.LOG.error("selftest: account switch FAILED: {}", problem);
			}
		} catch (Exception e) {
			ArcticMod.LOG.error("selftest: account switch FAILED", e);
		}
	}

	private static void waitForLook(int attempt) {
		UUID self = ArcticClient.platform().playerId();
		Look look = ArcticClient.looks().lookFor(self);
		boolean cape = look != null && ArcticClient.looks().texture(look.cape);
		boolean skin = look != null && (look.skin == null || ArcticClient.looks().texture(look.skin));
		if (cape && skin) {
			ArcticMod.LOG.info("selftest: look skin={} cape={} slim={}", look.skin, look.cape, look.slim);
			ArcticMod.LOG.info("selftest: cape frame now {}", ArcticClient.looks().frame(look.cape));
			TIMER.schedule(() -> ArcticMod.LOG.info("selftest: cape frame later {}", ArcticClient.looks().frame(look.cape)), 300, TimeUnit.MILLISECONDS);
			tour();
		} else if (attempt < 20) {
			TIMER.schedule(() -> waitForLook(attempt + 1), 1, TimeUnit.SECONDS);
		} else {
			ArcticMod.LOG.error("selftest: no look for {} (is the Arctic server running?)", self);
			tour();
		}
	}

	/** Screenshot the title, each Arctic menu tab, the HUD editor and a vanilla screen. */
	private static void tour() {
		Runnable[] steps = {
				() -> shot("title"),
				() -> {
					// Start from the title menu, whatever happened meanwhile.
					Compat.setScreen(new PageScreen(ArcticClient.titleMenu(), null));
					soon(SelfTest::clickOptions);
				},
				() -> open("mods", "menu-mods"),
				() -> open("hud.fps", "menu-hud-fps"),
				() -> open("hud.keystrokes", "menu-hud-keystrokes"),
				() -> open("crosshair", "menu-crosshair"),
				() -> open("packs", "menu-packs"),
				() -> open("settings", "menu-settings"),
				() -> {
					// Proxy page: Tab focuses the address box, then type into it.
					Menus.select("proxy");
					Compat.setScreen(null);
					ArcticClient.platform().openPage(Menus.selected());
					soon(() -> {
						com.arcticlauncher.client.ui.Page page = ((PageScreen) Compat.screen()).page();
						page.keyPressed(com.arcticlauncher.client.Keys.TAB, 0);
						for (char c : "proxy.example".toCharArray()) {
							page.charTyped(c);
						}
						page.keyPressed(com.arcticlauncher.client.Keys.TAB, 0);
						page.charTyped('9');
						soon(() -> shot("menu-account"));
					});
				},
				() -> {
					ArcticClient.platform().openPage(new HudEditor());
					later(() -> shot("hud-editor"));
				},
				() -> {
					// The game's multiplayer list opens Arctic's in its place.
					Compat.setScreen(new net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen(
							new net.minecraft.client.gui.screens.TitleScreen()));
					later(() -> {
						ArcticMod.LOG.info("selftest: multiplayer screen is {}", Compat.screen().getClass().getSimpleName());
						shot("servers");
					});
				},
				() -> {
					ArcticClient.platform().openPage(new com.arcticlauncher.client.servers.DisconnectedPage("Connection Lost", "Timed out"));
					later(() -> shot("disconnected"));
				},
				() -> {
					// The HUD as text, back through the checks, into a fresh config.
					com.google.gson.JsonObject bundle = com.arcticlauncher.client.share.Shares.bundle("hud", ArcticClient.config());
					String text = com.arcticlauncher.client.share.Shares.toText(bundle);
					try {
						com.arcticlauncher.client.config.ClientConfig copy = new com.arcticlauncher.client.config.ClientConfig();
						String done = com.arcticlauncher.client.share.Shares.apply(com.arcticlauncher.client.share.Shares.parse(text), copy);
						ArcticMod.LOG.info("selftest: share text {} chars -> {} ({} widgets, same {})", text.length(), done, copy.hud.size(),
								copy.hud.size() == ArcticClient.config().hud.size());
					} catch (Exception e) {
						ArcticMod.LOG.error("selftest: FAILED share text round trip", e);
					}
					// A code from the server, then used again from the "Use a code" page.
					com.arcticlauncher.client.share.ShareService.share("hud");
					TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
						java.util.regex.Matcher m = java.util.regex.Pattern.compile("[a-z0-9]{4}-[a-z0-9]{4}")
								.matcher(com.arcticlauncher.client.share.ShareService.status());
						String code = m.find() ? m.group() : "";
						int before = ArcticClient.config().hud.size();
						ArcticMod.LOG.info("selftest: share gave {} ({})", code, com.arcticlauncher.client.share.ShareService.status());
						ArcticClient.config().hud.clear();
						ArcticClient.platform().openPage(new com.arcticlauncher.client.menu.SharePage());
						com.arcticlauncher.client.share.ShareService.use(code, () -> ArcticMod.LOG.info(
								"selftest: share code applied, {} of {} widgets back", ArcticClient.config().hud.size(), before));
						soon(() -> shot("share-use"));
					}), 1, TimeUnit.SECONDS);
				},
				() -> {
					Compat.setScreen(null);
					ArcticClient.platform().action(MenuAction.OPTIONS);
					later(() -> shot("options"));
				},
				() -> {
					// Switch accounts on the title screen through the launcher's bridge.
					Menus.select("account");
					Compat.setScreen(null);
					ArcticClient.platform().openPage(Menus.selected());
					ArcticMod.LOG.info("selftest: bridge available {}", ArcticClient.accounts().available());
					TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
						shot("menu-accounts");
						for (com.arcticlauncher.client.account.AccountSwitcher.Entry e : ArcticClient.accounts().accounts()) {
							if (!e.name.equals(Minecraft.getInstance().getUser().getName())) {
								ArcticClient.accounts().switchTo(e);
								break;
							}
						}
					}), 3, TimeUnit.SECONDS);
					TIMER.schedule(() -> Minecraft.getInstance().execute(() -> {
						ArcticMod.LOG.info("selftest: after switching, playing as {} ({})", Minecraft.getInstance().getUser().getName(),
								ArcticClient.accounts().status());
						Compat.setScreen(new PageScreen(ArcticClient.titleMenu(), null));
					}), 6, TimeUnit.SECONDS);
					TIMER.schedule(() -> Minecraft.getInstance().execute(() -> shot("title-after-switch")), 8, TimeUnit.SECONDS);
				},
				() -> {
					// Right Shift over a vanilla screen opens the Arctic menu.
					//#if MC >= 26.3
					Minecraft mc = Minecraft.getInstance();
					mc.keyboardHandler.keyPress(mc.getWindow().handle(), com.arcticlauncher.mod.compat.KeyCodes.PRESS,
							new net.minecraft.client.input.KeyEvent(com.arcticlauncher.mod.compat.KeyCodes.RIGHT_SHIFT, 0, 0));
					ArcticMod.LOG.info("selftest: right shift over options opened {}",
							Compat.screen() instanceof PageScreen ? ((PageScreen) Compat.screen()).page().getClass().getSimpleName()
									: name(Compat.screen()));
					soon(() -> shot("right-shift"));
					//#endif
				},
				() -> {
					// Leaving a world or a menu ends in setScreen(null): must be Arctic's title.
					Compat.setScreen(null);
					ArcticMod.LOG.info("selftest: back to title is {}", name(Compat.screen()));
				},
				() -> {
					ArcticMod.LOG.info("selftest: done");
					Minecraft.getInstance().stop();
				}};
		for (int i = 0; i < steps.length; i++) {
			Runnable step = steps[i];
			TIMER.schedule(() -> Minecraft.getInstance().execute(step), (long) i * STEP_SECONDS * 2, TimeUnit.SECONDS);
		}
	}

	/** Click the title menu's Options button through Minecraft's own input path. */
	private static void clickOptions() {
		Minecraft mc = Minecraft.getInstance();
		int w = mc.getWindow().getGuiScaledWidth();
		int h = mc.getWindow().getGuiScaledHeight();
		double scale = mc.getWindow().getGuiScale();
		double x = (w / 2 - 90) * scale;
		double y = (h / 4 + 138) * scale;
		ArcticMod.LOG.info("selftest: clicking at gui ({}, {}) on {}", x / scale, y / scale, name(Compat.screen()));
		//#if MC >= 26.3
		if (!mc.isWindowActive()) {
			// Minecraft ignores clicks on an unfocused window; click the screen itself.
			ArcticMod.LOG.info("selftest: window not focused, clicking the screen directly");
			Compat.click(Compat.screen(), x / scale, y / scale);
			soon(() -> ArcticMod.LOG.info("selftest: after click the screen is {}", name(Compat.screen())));
			return;
		}
		long window = mc.getWindow().handle();
		mc.mouseHandler.onMove(window, x, y, 0, 0);
		mc.mouseHandler.onMove(window, x, y, 0, 0);
		MouseButtonInfo left = new MouseButtonInfo(com.arcticlauncher.mod.compat.KeyCodes.MOUSE_LEFT, 0);
		mc.mouseHandler.onButton(window, left, com.arcticlauncher.mod.compat.KeyCodes.PRESS);
		mc.mouseHandler.onButton(window, left, com.arcticlauncher.mod.compat.KeyCodes.RELEASE);
		//#else
		// Older versions keep the input handler private: click the screen directly.
		Compat.click(Compat.screen(), x / scale, y / scale);
		//#endif
		soon(() -> {
			ArcticMod.LOG.info("selftest: after click the screen is {}", name(Compat.screen()));
			shot("after-click");
		});
	}

	private static String name(Object screen) {
		return screen == null ? "none" : screen.getClass().getSimpleName();
	}

	private static void open(String tab, String name) {
		Menus.select(tab);
		Compat.setScreen(null);
		ArcticClient.platform().openPage(Menus.selected());
		later(() -> shot(name));
	}

	/** A second from now, well inside the current step. */
	private static void soon(Runnable r) {
		TIMER.schedule(() -> Minecraft.getInstance().execute(r), 1, TimeUnit.SECONDS);
	}

	private static void later(Runnable r) {
		TIMER.schedule(() -> Minecraft.getInstance().execute(r), STEP_SECONDS, TimeUnit.SECONDS);
	}

	static void shot(String name) {
		Minecraft mc = Minecraft.getInstance();
		//#if MC >= 26.2
		Screenshot.grab(mc, false);
		//#else
		//#if MC >= 1.17
		Screenshot.grab(mc.gameDirectory, mc.getMainRenderTarget(), message -> {});
		//#else
		Screenshot.grab(mc.gameDirectory, mc.getWindow().getWidth(), mc.getWindow().getHeight(), mc.getMainRenderTarget(), message -> {});
		//#endif
		//#endif
		ArcticMod.LOG.info("selftest: screenshot {}", name);
	}
}
