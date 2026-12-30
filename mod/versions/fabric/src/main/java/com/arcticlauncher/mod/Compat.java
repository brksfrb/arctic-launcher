package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.Badge;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.User;
import net.minecraft.world.entity.player.Player;
//#if MC >= 1.21.9
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
//#endif
import net.minecraft.client.gui.screens.Screen;
//#if MC >= 1.21
import net.minecraft.client.gui.screens.options.OptionsScreen;
//#else
import net.minecraft.client.gui.screens.OptionsScreen;
//#endif
//#if MC >= 1.21.6
//#if MC >= 26.2
import net.minecraft.client.gui.Hud;
//#else
import net.minecraft.client.gui.Gui;
//#endif
import net.minecraft.core.Holder;
import net.minecraft.world.effect.MobEffect;
//#endif

/**
 * The places where Minecraft versions differ, so the rest of the adapter
 * reads the same everywhere. Mixin descriptors that differ live here too.
 */
public final class Compat {

	/** The registry path of a particle ("smoke", "flame", …), or null. */
	public static String particlePath(net.minecraft.core.particles.ParticleOptions options) {
		//#if MC >= 1.19.3
		var id = net.minecraft.core.registries.BuiltInRegistries.PARTICLE_TYPE.getKey(options.getType());
		//#else
		net.minecraft.resources.ResourceLocation id = net.minecraft.core.Registry.PARTICLE_TYPE.getKey(options.getType());
		//#endif
		return id == null ? null : id.getPath();
	}
	/** GuiGraphics.blitSprite(pipeline, sprite, x, y, w, h, color). */
	//#if MC >= 26.4
	public static final String BLIT_SPRITE_TINTED = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIIII)V";
	public static final String BLIT_SPRITE = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIII)V";
	//#elif MC >= 26.3
	public static final String BLIT_SPRITE_TINTED = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIIII)V";
	public static final String BLIT_SPRITE = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V";
	//#elif MC >= 1.21.6
	public static final String BLIT_SPRITE_TINTED = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIIII)V";
	public static final String BLIT_SPRITE = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V";
	//#elif MC >= 1.21.2
	// 1.21.2 - 1.21.5 sprites take a RenderType function instead of a pipeline.
	public static final String BLIT_SPRITE_TINTED = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Ljava/util/function/Function;Lnet/minecraft/resources/Identifier;IIIII)V";
	public static final String BLIT_SPRITE = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Ljava/util/function/Function;Lnet/minecraft/resources/Identifier;IIII)V";
	//#else
	// Before 1.21.2 blitSprite has no RenderType lookup at all.
	public static final String BLIT_SPRITE_TINTED = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lnet/minecraft/resources/Identifier;IIIII)V";
	public static final String BLIT_SPRITE = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lnet/minecraft/resources/Identifier;IIII)V";
	//#endif

	/** Zoom, Freelook, Fullbright and the rest of the Features/View/Crosshair tabs: every version. */
	public static final boolean FEATURES = true;

	private Compat() {}

	public static boolean visible(net.minecraft.client.gui.components.AbstractWidget widget) {
		//#if MC >= 26.4
		return widget.isVisible();
		//#else
		return widget.visible;
		//#endif
	}

	public static void visible(net.minecraft.client.gui.components.AbstractWidget widget, boolean visible) {
		//#if MC >= 26.4
		widget.setVisible(visible);
		//#else
		widget.visible = visible;
		//#endif
	}

	/** Plain text (Component.literal from 1.19; TextComponent before). */
	public static net.minecraft.network.chat.MutableComponent literal(String text) {
		//#if MC >= 1.19
		return net.minecraft.network.chat.Component.literal(text);
		//#else
		return new net.minecraft.network.chat.TextComponent(text);
		//#endif
	}

	/** Translated text. */
	public static net.minecraft.network.chat.MutableComponent translatable(String key, Object... args) {
		//#if MC >= 1.19
		return net.minecraft.network.chat.Component.translatable(key, args);
		//#else
		return new net.minecraft.network.chat.TranslatableComponent(key, args);
		//#endif
	}

	/** No text. */
	public static net.minecraft.network.chat.MutableComponent empty() {
		//#if MC >= 1.19
		return net.minecraft.network.chat.Component.empty();
		//#else
		return new net.minecraft.network.chat.TextComponent("");
		//#endif
	}

	/** The translation key of a translated text, or null. */
	public static String translationKey(net.minecraft.network.chat.Component text) {
		//#if MC >= 1.19
		return text.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents
				? ((net.minecraft.network.chat.contents.TranslatableContents) text.getContents()).getKey() : null;
		//#else
		return text instanceof net.minecraft.network.chat.TranslatableComponent
				? ((net.minecraft.network.chat.TranslatableComponent) text).getKey() : null;
		//#endif
	}

	/** A widget's left edge (a method from 1.19.3, a field before). */
	public static int widgetX(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.19.3
		return w.getX();
		//#else
		return w.x;
		//#endif
	}

	public static int widgetHeight(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.16
		return w.getHeight();
		//#else
		// No getter before 1.16.
		return ((com.arcticlauncher.mod.mixin.WidgetHeightAccess) w).arctic$height();
		//#endif
	}

	/** Move and size a widget (its height has a setter from 1.20.2, see WidgetHeightAccess). */
	public static void widgetBounds(net.minecraft.client.gui.components.AbstractWidget w, int x, int y, int width, int height) {
		//#if MC >= 1.19.3
		w.setX(x);
		w.setY(y);
		//#else
		w.x = x;
		w.y = y;
		//#endif
		w.setWidth(width);
		//#if MC >= 1.20.2
		w.setHeight(height);
		//#else
		((com.arcticlauncher.mod.mixin.WidgetHeightAccess) w).arctic$setHeight(height);
		//#endif
	}


	public static int widgetY(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.19.3
		return w.getY();
		//#else
		return w.y;
		//#endif
	}

	/** Mouse over or keyboard focused (isHovered() meant this before 1.18 renamed it). */
	public static boolean widgetHovered(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.18
		return w.isHoveredOrFocused();
		//#else
		return w.isHovered();
		//#endif
	}

	/** Whether a widget accepts clicks (isActive() only exists from 1.17). */
	public static boolean widgetActive(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.17
		return w.isActive();
		//#else
		return w.active;
		//#endif
	}

	/** Frames drawn in the last second. */
	public static int fps() {
		//#if MC >= 1.19.4
		return Minecraft.getInstance().getFps();
		//#else
		String fps = Minecraft.getInstance().fpsString;
		int end = fps.indexOf(' ');
		try {
			return Integer.parseInt(end > 0 ? fps.substring(0, end) : fps);
		} catch (NumberFormatException e) {
			return 0;
		}
		//#endif
	}

	/** Send chat, or a command when it starts with "/". */
	public static void sendChat(String text) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || text == null || text.isEmpty()) {
			return;
		}
		//#if MC >= 1.19.3
		if (text.startsWith("/")) {
			mc.player.connection.sendCommand(text.substring(1));
		} else {
			mc.player.connection.sendChat(text);
		}
		//#elif MC >= 1.19
		if (text.startsWith("/")) {
			mc.player.commandUnsigned(text.substring(1));
		} else {
			mc.player.chatSigned(text, null);
		}
		//#else
		mc.player.chat(text);
		//#endif
	}

	// ---- Keys --------------------------------------------------------------------

	private static InputConstants.Key knownKey(String name, java.util.function.Function<String, InputConstants.Key> lookup) {
		try {
			return lookup.apply(name);
		} catch (IllegalArgumentException | StringIndexOutOfBoundsException unsupported) {
			// Saved names can be malformed or come from another version.
			return null;
		}
	}

	/** Is a key (by Minecraft name) held? */
	public static boolean keyDown(String name) {
		return keyDown(name, InputConstants::getKey);
	}

	static boolean keyDown(String name, java.util.function.Function<String, InputConstants.Key> lookup) {
		InputConstants.Key key = knownKey(name, lookup);
		// Unbound ("key.keyboard.unknown" is -1): asking GLFW about it logs a GL error every frame.
		if (key == null || key.getValue() < 0) {
			return false;
		}
		if (key.getType() == InputConstants.Type.MOUSE) {
			int button = key.getValue();
			return button >= 0 && button < MOUSE_BUTTONS.length && MOUSE_BUTTONS[button];
		}
		//#if MC >= 26.3
		return InputConstants.isKeyDown(key.getValue());
		//#elif MC >= 1.21.9
		return InputConstants.isKeyDown(mc().getWindow(), key.getValue());
		//#elif MC >= 1.14
		return InputConstants.isKeyDown(mc().getWindow().getWindow(), key.getValue());
		//#else
		return org.lwjgl.glfw.GLFW.glfwGetKey(mc().getWindow().getWindow(), key.getValue()) == org.lwjgl.glfw.GLFW.GLFW_PRESS;
		//#endif
	}

	static void registerTexture(net.minecraft.resources.Identifier id, DynamicTexture texture) {
		//#if MC >= 26.4
		texture.register(mc().getTextureManager(), id);
		//#else
		mc().getTextureManager().register(id, texture);
		//#endif
	}

	/** Like {@link #texture}, but filtered linearly: for a picture that is drawn turned. */
	public static DynamicTexture smoothTexture(String name, NativeImage image) {
		return new SmoothTexture(name, image);
	}

	//#if MC >= 1.19.3
	/** Reused, so turning allocates nothing per frame (render thread only). */
	private static final org.joml.Quaternionf TURN = new org.joml.Quaternionf();
	//#endif

	/** Turn the pose clockwise about Z by radians (GUI pose: Matrix3x2fStack from 1.21.6, PoseStack before). */
	public static void turnZ(
			//#if MC >= 1.21.6
			org.joml.Matrix3x2fStack pose,
			//#else
			com.mojang.blaze3d.vertex.PoseStack pose,
			//#endif
			float radians) {
		//#if MC >= 1.21.6
		pose.rotate(radians);
		//#elif MC >= 1.19.3
		pose.mulPose(TURN.rotationZ(radians));
		//#elif MC >= 1.15
		pose.mulPose(com.mojang.math.Vector3f.ZP.rotation(radians));
		//#else
		pose.rotate(radians, 0f, 0f, 1f);
		//#endif
	}

	/** Turn the pose Z, then Y, then X (radians), the order a model part turns in. */
	public static void turnZYX(com.mojang.blaze3d.vertex.PoseStack pose, float x, float y, float z) {
		//#if MC >= 26.3
		pose.rotate(TURN.rotationZYX(z, y, x));
		//#elif MC >= 1.19.3
		pose.mulPose(TURN.rotationZYX(z, y, x));
		//#elif MC >= 1.15
		pose.mulPose(com.mojang.math.Vector3f.ZP.rotation(z));
		pose.mulPose(com.mojang.math.Vector3f.YP.rotation(y));
		pose.mulPose(com.mojang.math.Vector3f.XP.rotation(x));
		//#else
		pose.rotate(z, 0f, 0f, 1f);
		pose.rotate(y, 0f, 1f, 0f);
		pose.rotate(x, 1f, 0f, 0f);
		//#endif
	}

	/** The game window's native handle (GLFW or SDL). */
	public static long windowHandle() {
		//#if MC >= 1.21.9
		return mc().getWindow().handle();
		//#else
		return mc().getWindow().getWindow();
		//#endif
	}

	/** The hotbar slot in hand (0-8). */
	public static int selectedSlot(net.minecraft.world.entity.player.Player p) {
		//#if MC >= 1.21.5
		return inventory(p).getSelectedSlot();
		//#else
		return inventory(p).selected;
		//#endif
	}

	public static void selectSlot(net.minecraft.world.entity.player.Player p, int slot) {
		//#if MC >= 1.21.5
		inventory(p).setSelectedSlot(slot);
		//#else
		inventory(p).selected = slot;
		//#endif
	}

	/** The mouse in GUI coordinates. */
	public static double[] guiMouse() {
		Minecraft mc = mc();
		com.mojang.blaze3d.platform.Window w = mc.getWindow();
		//#if MC >= 26.4
		return new double[] {mc.mouseHandler.getScaledXPos(w), mc.mouseHandler.getScaledYPos(w)};
		//#else
		return new double[] {
				mc.mouseHandler.xpos() * w.getGuiScaledWidth() / Math.max(1, w.getScreenWidth()),
				mc.mouseHandler.ypos() * w.getGuiScaledHeight() / Math.max(1, w.getScreenHeight()),
		};
		//#endif
	}

	/** Mouse buttons held right now (kept by MouseHandlerMixin; some versions can't be asked). */
	private static final boolean[] MOUSE_BUTTONS = new boolean[8];

	public static void mouseButton(int button, boolean down) {
		if (button >= 0 && button < MOUSE_BUTTONS.length) {
			MOUSE_BUTTONS[button] = down;
		}
	}

	/** Is this mouse button down right now, whatever is on the screen? */
	static boolean mouseHeld(int button) {
		return button >= 0 && button < MOUSE_BUTTONS.length && MOUSE_BUTTONS[button];
	}

	/** The Minecraft name of a keyboard key code, like "key.keyboard.c". */
	public static String keyName(int code) {
		//#if MC >= 26.3
		return InputConstants.Type.KEYBOARD.getOrCreate(code).getName();
		//#else
		return InputConstants.Type.KEYSYM.getOrCreate(code).getName();
		//#endif
	}

	/** The name of the game key binding on this key ("Jump"), or null. Settings screens only, so it may allocate. */
	public static String keyUsedBy(String name) {
		//#if MC >= 1.16
		if (name == null || name.endsWith(".unknown")) {
			return null;
		}
		for (net.minecraft.client.KeyMapping k : mc().options.keyMappings) {
			if (name.equals(k.saveString())) {
				return net.minecraft.client.resources.language.I18n.get(k.getName());
			}
		}
		//#endif
		return null;
	}

	public static String keyLabel(String name) {
		return keyLabel(name, InputConstants::getKey, windowReady());
	}

	static String keyLabel(String name, java.util.function.Function<String, InputConstants.Key> lookup) {
		return keyLabel(name, lookup, true);
	}

	/**
	 * Until the game's window exists, GLFW is not initialized: asking it for a key's layout name
	 * (getDisplayName, glfwGetKeyName) leaves "library is not initialized" pending, and the game
	 * then stops at startup (crash #1050). Before that, the plain name is shown ("RIGHT.SHIFT").
	 */
	static String keyLabel(String name, java.util.function.Function<String, InputConstants.Key> lookup, boolean windowReady) {
		if (!windowReady) {
			return plainKeyLabel(name);
		}
		InputConstants.Key key = knownKey(name, lookup);
		if (key == null) {
			return name;
		}
		//#if MC >= 1.16
		return key.getDisplayName().getString();
		//#else
		// Keys named by translation ("key.keyboard.f9"), else by the keyboard layout's letter.
		String label = net.minecraft.client.resources.language.I18n.get(key.getName());
		if (!label.equals(key.getName())) {
			return label;
		}
		String letter = org.lwjgl.glfw.GLFW.glfwGetKeyName(key.getValue(), 0);
		return letter != null ? letter.toUpperCase(java.util.Locale.ROOT) : key.getName();
		//#endif
	}

	/** A key's name without the game's prefix, upper case: the label to show where the game can't be asked. */
	static String plainKeyLabel(String name) {
		if (name == null) {
			return "";
		}
		for (String prefix : new String[] {"key.keyboard.", "key.mouse."}) {
			if (name.startsWith(prefix)) {
				name = name.substring(prefix.length());
				break;
			}
		}
		return name.toUpperCase(java.util.Locale.ROOT);
	}

	/** Has the game made its window (so GLFW is up)? False while mods are still initializing. */
	static boolean windowReady() {
		Minecraft game = Minecraft.getInstance();
		return game != null && game.getWindow() != null;
	}

	// ---- World -------------------------------------------------------------------

	/** World time in ticks: the overworld's day clock, as getDayTime() was before 26.1 moved it to world clocks. */
	public static long dayTime(net.minecraft.world.level.Level level) {
		//#if MC >= 26.1
		// Not game time: that keeps counting through /time set and with the daylight cycle off.
		return level.getOverworldClockTime();
		//#else
		return level.getDayTime();
		//#endif
	}

	/** The biome's id path, like "snowy_plains". */
	public static String biomeId(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos pos) {
		//#if MC >= 1.18.2
		return level.getBiome(pos).unwrapKey()
				//#if MC >= 1.21.11
				.map(key -> key.identifier().getPath())
				//#else
				.map(key -> key.location().getPath())
				//#endif
				.orElse(null);
		//#elif MC >= 1.16.2
		net.minecraft.resources.ResourceLocation id = level.registryAccess()
				.registryOrThrow(net.minecraft.core.Registry.BIOME_REGISTRY).getKey(level.getBiome(pos));
		return id == null ? null : id.getPath();
		//#elif MC >= 1.14
		net.minecraft.resources.ResourceLocation id = net.minecraft.core.Registry.BIOME.getKey(level.getBiome(pos));
		return id == null ? null : id.getPath();
		//#else
		net.minecraft.resources.ResourceLocation id = net.minecraft.core.Registry.BIOME.getKey(level.method_8577(pos));
		return id == null ? null : id.getPath();
		//#endif
	}

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	public static Screen screen() {
		//#if MC >= 26.2
		return mc().gui.screen();
		//#else
		return mc().screen;
		//#endif
	}

	/** The world's field of view last frame (before 26.1, where Camera doesn't keep it). */
	public static volatile double worldFov = 70;

	public static void setScreen(Screen screen) {
		//#if MC >= 26.2
		mc().gui.setScreen(screen);
		//#else
		mc().setScreen(screen);
		//#endif
	}

	/** F1 is on (the vanilla HUD is hidden). */
	public static boolean hudHidden() {
		//#if MC >= 26.2
		return mc().gui.hud.isHidden();
		//#else
		return mc().options.hideGui;
		//#endif
	}

	/** Shows or hides the vanilla HUD (F1), as the key would. */
	public static void setHudHidden(boolean hidden) {
		//#if MC >= 26.2
		if (mc().gui.hud.isHidden() != hidden) {
			mc().gui.hud.toggle();
		}
		//#else
		mc().options.hideGui = hidden;
		//#endif
	}

	/** F3 is on (the debug overlay is showing). */
	public static boolean debugScreenShowing() {
		//#if MC >= 1.21.11
		// showDebugScreen() is also true while any debug entry is on (F3+B hitboxes, chunk borders, or Arctic's own
		// switches for them), which would hide the HUD widgets: only the overlay itself counts.
		return mc().debugEntries.isOverlayVisible();
		//#else
		//#if MC >= 1.20.2
		return mc().getDebugOverlay().showDebugScreen();
		//#else
		// Before 1.20.2 there's no queryable overlay object, just the option flag.
		return mc().options.renderDebug;
		//#endif
		//#endif
	}

	//#if MC >= 1.21.6
	/** The mob effect's icon in the GUI sprite atlas (26.2 split Hud out of Gui). */
	public static net.minecraft.resources.Identifier mobEffectSprite(Holder<MobEffect> effect) {
		//#if MC >= 26.2
		return Hud.getMobEffectSprite(effect);
		//#else
		return Gui.getMobEffectSprite(effect);
		//#endif
	}
	//#endif

	/** The player's walking speed from the abilities (the view's speed change is measured against it). */
	public static double walkingSpeed(net.minecraft.world.entity.player.Player player) {
		//#if MC >= 1.17
		return player.getAbilities().getWalkingSpeed();
		//#else
		return player.abilities.getWalkingSpeed();
		//#endif
	}

	/** The angle about the up axis (radians) that turns a flat item to face the camera. */
	public static float faceCamera() {
		net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
		//#if MC >= 1.14
		//#if MC >= 26.2
		net.minecraft.client.Camera cam = mc.gameRenderer.mainCamera();
		//#else
		net.minecraft.client.Camera cam = mc.gameRenderer.getMainCamera();
		//#endif
		//#if MC >= 1.21.11
		float yaw = cam.yRot();
		//#else
		float yaw = cam.getYRot();
		//#endif
		//#else
		float yaw = mc.getCameraEntity() == null ? 0F : mc.getCameraEntity().yRot;
		//#endif
		return (float) Math.PI - yaw * ((float) Math.PI / 180F);
	}

	/** A GPU texture for an image (named for debugging where supported). */
	public static DynamicTexture texture(String name, NativeImage image) {
		//#if MC >= 1.21.5
		return new DynamicTexture(() -> name, image);
		//#else
		return new DynamicTexture(image);
		//#endif
	}

	/** A left click on a screen, without going through the input handler. */
	public static void click(Screen screen, double x, double y) {
		//#if MC >= 1.21.9
		MouseButtonEvent event = new MouseButtonEvent(x, y, new MouseButtonInfo(com.arcticlauncher.mod.compat.KeyCodes.MOUSE_LEFT, 0));
		screen.mouseClicked(event, false);
		screen.mouseReleased(event);
		//#else
		screen.mouseClicked(x, y, com.arcticlauncher.mod.compat.KeyCodes.MOUSE_LEFT);
		screen.mouseReleased(x, y, com.arcticlauncher.mod.compat.KeyCodes.MOUSE_LEFT);
		//#endif
	}

	public static void joinServer(String serverId) throws Exception {
		User user = mc().getUser();
		//#if MC >= 1.21.9
		mc().services().sessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
		//#elif MC >= 1.20.2
		mc().getMinecraftSessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
		//#else
		// Before 1.20.2 authlib's joinServer took a full GameProfile, not just the id.
		mc().getMinecraftSessionService().joinServer(user.getGameProfile(), user.getAccessToken(), serverId);
		//#endif
	}

	public static String playerName(Player player) {
		//#if MC >= 1.21.9
		return player.getPlainTextName();
		//#else
		return player.getScoreboardName();
		//#endif
	}

	public static Screen optionsScreen(Screen parent) {
		//#if MC >= 26.1 && MC < 26.3
		return new OptionsScreen(parent, mc().options, false);
		//#else
		return new OptionsScreen(parent, mc().options);
		//#endif
	}

	/** A player's UUID (authlib 7 made GameProfile a record). */
	public static java.util.UUID profileId(com.mojang.authlib.GameProfile profile) {
		//#if MC >= 1.21.9
		return profile.id();
		//#else
		return profile.getId();
		//#endif
	}

	/** A player's name (authlib 7 made GameProfile a record). */
	public static String profileName(com.mojang.authlib.GameProfile profile) {
		//#if MC >= 1.21.9
		return profile.name();
		//#else
		return profile.getName();
		//#endif
	}

	/** A namespaced id (1.21 replaced the public constructor with this factory). */
	public static net.minecraft.resources.Identifier id(String namespace, String path) {
		//#if MC >= 1.21
		return net.minecraft.resources.Identifier.fromNamespaceAndPath(namespace, path);
		//#else
		return new net.minecraft.resources.Identifier(namespace, path);
		//#endif
	}

	/** A PvP tier to put before a name: "HT3" in the tier's color, the mode, a bar. */
	public static net.minecraft.network.chat.MutableComponent tierTag(com.arcticlauncher.client.tiers.Tiers.Tag tag) {
		//#if MC >= 1.16
		String rest = (tag.mode == null ? "" : " §7" + tag.mode) + " §8| §r";
		net.minecraft.network.chat.TextColor color = net.minecraft.network.chat.TextColor.fromRgb(tag.rgb);
		return empty().append(literal(tag.tier).withStyle(style -> style.withColor(color))).append(literal(rest));
		//#else
		return literal(tag.formatted());
		//#endif
	}

	/** Non-reset scoreboard team color for {@code player}, or null. */
	public static Integer teamRgb(Player player) {
		if (player == null) return null;
		net.minecraft.world.scores.Team team = player.getTeam();
		if (team == null) return null;
		//#if MC >= 26.2
		java.util.Optional<net.minecraft.world.scores.TeamColor> color = team.getColor();
		return color == null || color.isEmpty() ? null : color.get().rgb();
		//#else
		net.minecraft.ChatFormatting color = team.getColor();
		return color == null || color == net.minecraft.ChatFormatting.RESET ? null : color.getColor();
		//#endif
	}

	/** Apply {@code style} to {@code name}, honoring server/team colors when {@code keepTeamColors} is on. */
	public static net.minecraft.network.chat.Component styledNametag(
			net.minecraft.network.chat.Component name, Integer teamRgb,
			com.arcticlauncher.client.looks.NametagStyle style, long timeMs, boolean anims, boolean keepTeamColors) {
		if (style == null || !style.hasCustomTextStyle()) {
			return name;
		}
		boolean componentColored = hasExplicitColor(name, 0);
		boolean hasServerColor = teamRgb != null || componentColored;
		boolean overrideColor = !(keepTeamColors && hasServerColor);
		if (!overrideColor) {
			// Server/team color wins: only apply subtle shine/pulse highlight over a plain single-team color, never recolor rich tags.
			String anim = style.nameAnim;
			boolean subtleAnim = anims && (com.arcticlauncher.client.looks.NametagStyle.ANIM_SHINE.equals(anim)
					|| com.arcticlauncher.client.looks.NametagStyle.ANIM_PULSE.equals(anim));
			if (!subtleAnim || teamRgb == null || componentColored) {
				return name;
			}
		}
		String raw = name.getString();
		if (raw.isEmpty()) {
			return name;
		}
		String stripped = stripFormattingCodes(raw);
		int len = stripped.length();
		if (len == 0) {
			return name;
		}
		long sampleTime = anims ? timeMs : 0L;
		int fallbackRgb = teamRgb != null ? teamRgb : 0xFFFFFF;
		net.minecraft.network.chat.MutableComponent out = empty();
		int runStart = 0;
		int runRgb = style.sampleNameRgb(fallbackRgb, 0, len, sampleTime, overrideColor);
		for (int i = 1; i <= len; i++) {
			int nextRgb = i < len ? style.sampleNameRgb(fallbackRgb, i, len, sampleTime, overrideColor) : runRgb + 1;
			if (nextRgb != runRgb) {
				out.append(coloredSegment(stripped.substring(runStart, i), name.getStyle(), runRgb));
				runStart = i;
				runRgb = nextRgb;
			}
		}
		return out;
	}

	private static net.minecraft.network.chat.MutableComponent coloredSegment(
			String text, net.minecraft.network.chat.Style base, int rgb) {
		//#if MC >= 1.16
		net.minecraft.network.chat.TextColor tc = net.minecraft.network.chat.TextColor.fromRgb(rgb & 0xFFFFFF);
		return literal(text).withStyle(base.withColor(tc));
		//#else
		return literal("\u00a7" + nearestFormattingCode(rgb) + text);
		//#endif
	}

	//#if MC < 1.16
	private static final int[] LEGACY_PALETTE = {
		0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
		0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF
	};
	private static final char[] LEGACY_CODES = "0123456789abcdef".toCharArray();

	private static char nearestFormattingCode(int rgb) {
		int r = (rgb >>> 16) & 255, g = (rgb >>> 8) & 255, b = rgb & 255;
		int best = 15, bestDist = Integer.MAX_VALUE;
		for (int i = 0; i < LEGACY_PALETTE.length; i++) {
			int pr = (LEGACY_PALETTE[i] >>> 16) & 255;
			int pg = (LEGACY_PALETTE[i] >>> 8) & 255;
			int pb = LEGACY_PALETTE[i] & 255;
			int d = (r - pr) * (r - pr) + (g - pg) * (g - pg) + (b - pb) * (b - pb);
			if (d < bestDist) {
				bestDist = d;
				best = i;
			}
		}
		return LEGACY_CODES[best];
	}
	//#endif

	private static boolean hasExplicitColor(net.minecraft.network.chat.Component c, int depth) {
		if (c == null || depth > 8) return false;
		if (c.getStyle().getColor() != null) return true;
		String raw = c.getString();
		for (int i = 0; i + 1 < raw.length(); i++) {
			if (raw.charAt(i) == '\u00a7') {
				char code = Character.toLowerCase(raw.charAt(i + 1));
				if ((code >= '0' && code <= '9') || (code >= 'a' && code <= 'f')) {
					return true;
				}
			}
		}
		for (net.minecraft.network.chat.Component sibling : c.getSiblings()) {
			if (hasExplicitColor(sibling, depth + 1)) return true;
		}
		return false;
	}

	private static String stripFormattingCodes(String s) {
		StringBuilder sb = null;
		for (int i = 0; i < s.length(); i++) {
			if (s.charAt(i) == '\u00a7' && i + 1 < s.length()) {
				if (sb == null) {
					sb = new StringBuilder(s.length());
					sb.append(s, 0, i);
				}
				i++;
				continue;
			}
			if (sb != null) sb.append(s.charAt(i));
		}
		return sb == null ? s : sb.toString();
	}

	/** The wearer's badge spacer and its two-pixel gap. The draw path supplies the textured quad. */
	public static net.minecraft.network.chat.MutableComponent arcticBadgeWithGap(java.util.UUID wearer, boolean tab) {
		return arcticBadgeWithGap(wearer, tab, System.currentTimeMillis());
	}

	/** Quantized-time overload used by {@link NameTagDecor} so animated badges keep component caches steady. */
	public static net.minecraft.network.chat.MutableComponent arcticBadgeWithGap(java.util.UUID wearer, boolean tab, long timeMs) {
		int style = Badge.style(wearer);
		int role = Badge.roleIndex(Badge.role(wearer));
		int shine = Badge.shineFrame(wearer, timeMs);
		//#if MC < 1.16
		if (net.minecraft.client.Minecraft.getInstance().options.forceUnicodeFont) {
			return literal("");
		}
		if (shine >= 0) {
			return literal("\u00a7r" + Badge.zeroGlyph(style, role, tab) + Badge.shineGlyph(style, shine, tab) + "\u00a7r");
		}
		return literal("\u00a7r" + Badge.glyph(style, role, tab) + "\u00a7r");
		//#else
		if (shine >= 0) {
			String text = new String(new char[] { (char) (BadgeTexture.ZERO_SPACER + role), (char) (BadgeTexture.SHINE_SPACER + shine) });
			return literal(text).withStyle(badgeStyle(style, tab));
		}
		return literal(String.valueOf((char) (BadgeTexture.SPACER + role))).withStyle(badgeStyle(style, tab));
		//#endif
	}

	//#if MC >= 1.16
	/** The text style that puts a text in the font of badge picture {@code style}. */
	public static net.minecraft.network.chat.Style badgeStyle(int style, boolean tab) {
		net.minecraft.resources.Identifier font = id(ArcticMod.ID, Badge.definition(style).font + (tab ? "_tab" : ""));
		//#if MC >= 1.21.9
		net.minecraft.network.chat.Style badge = net.minecraft.network.chat.Style.EMPTY.withFont(new net.minecraft.network.chat.FontDescription.Resource(font));
		//#else
		net.minecraft.network.chat.Style badge = net.minecraft.network.chat.Style.EMPTY.withFont(font);
		//#endif
		// The badge picture has no drop shadow; the name text beside it keeps its own.
		// Before 1.21.4 a style can't say so, so BadgeShadowMixin omits the shadow-pass quad.
		//#if MC >= 1.21.11
		return badge.withoutShadow();
		//#elif MC >= 1.21.4
		return badge.withShadowColor(0);
		//#else
		return badge;
		//#endif
	}
	//#endif

	/** The Arctic snowflake (the speaker's picture, in font {@code arctic:badge}). */
	public static net.minecraft.network.chat.MutableComponent arcticBadge() {
		//#if MC < 1.16
		return literal("\u00a7b\u2744\u00a7r ");
		//#else
		return literal("").withStyle(badgeStyle(0, false));
		//#endif
	}

	/**
	 * Close the world's connection the way the pause menu does before
	 * leaving: a singleplayer server only stops once its player has quit, and
	 * leaving waits for it to stop. (From 1.21.9 leaving does this itself.)
	 */
	public static void quitLevel() {
		Minecraft mc = mc();
		if (mc.level == null) {
			return;
		}
		//#if MC >= 1.21.9
		//#elif MC >= 1.21.6
		mc.level.disconnect(net.minecraft.client.multiplayer.ClientLevel.DEFAULT_QUIT_MESSAGE);
		//#else
		mc.level.disconnect();
		//#endif
	}

	// ---- Entities (fields before 1.17) ----------------------------------------------

	public static net.minecraft.core.BlockPos blockPos(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.16
		return e.blockPosition();
		//#else
		return new net.minecraft.core.BlockPos(e);
		//#endif
	}

	/** The camera: 0 first person, 1 third person behind, 2 third person in front. */
	public static int camera() {
		//#if MC >= 1.16
		return mc().options.getCameraType().ordinal();
		//#else
		return mc().options.thirdPersonView;
		//#endif
	}

	public static void setCamera(int view) {
		//#if MC >= 1.16
		mc().options.setCameraType(net.minecraft.client.CameraType.values()[view]);
		//#else
		mc().options.thirdPersonView = view;
		//#endif
	}

	// ---- Button labels (plain strings before 1.16) -------------------------------------

	/** The button label's translation key (null if none; before 1.16 matched against {@code candidates}). */
	public static String labelKey(net.minecraft.client.gui.components.AbstractWidget w, java.util.Collection<String> candidates) {
		// A button renamed in the Menu Editor is still the same button.
		String renamed = MenuTweaks.renamedKey(w);
		if (renamed != null) return renamed;
		//#if MC >= 1.16
		return translationKey(w.getMessage());
		//#else
		for (String key : candidates) {
			if (net.minecraft.client.resources.language.I18n.get(key).equals(rawLabel(w))) {
				return key;
			}
		}
		return null;
		//#endif
	}

	/** Before 1.16 a label is a plain string (a field in 1.13, a getter from 1.14). */
	public static String rawLabel(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.16
		return w.getMessage().getString();
		//#elif MC >= 1.14
		return w.getMessage();
		//#else
		return w.message;
		//#endif
	}

	/** A widget's width (a getter from 1.14). */
	public static int widgetWidth(net.minecraft.client.gui.components.AbstractWidget w) {
		return w.getWidth();
	}

	/** The widgets of a screen: its children from 1.14, its buttons before (see ScreenButtonsAccess). */
	public static java.util.List<?> widgets(net.minecraft.client.gui.screens.Screen screen) {
		//#if MC >= 1.14
		return screen.children();
		//#else
		return ((com.arcticlauncher.mod.mixin.ScreenButtonsAccess) screen).arctic$buttons();
		//#endif
	}

	public static Object label(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.16
		return w.getMessage();
		//#else
		return rawLabel(w);
		//#endif
	}

	public static String labelText(net.minecraft.client.gui.components.AbstractWidget w) {
		//#if MC >= 1.16
		return w.getMessage().getString();
		//#else
		return rawLabel(w);
		//#endif
	}

	public static void setLabel(net.minecraft.client.gui.components.AbstractWidget w, Object label) {
		//#if MC >= 1.16
		w.setMessage((net.minecraft.network.chat.Component) label);
		//#else
		setRawLabel(w, label instanceof net.minecraft.network.chat.Component
				? ((net.minecraft.network.chat.Component) label).getColoredString() : (String) label);
		//#endif
	}

	public static void setRawLabel(net.minecraft.client.gui.components.AbstractWidget w, String label) {
		//#if MC >= 1.16
		w.setMessage(literal(label));
		//#elif MC >= 1.14
		w.setMessage(label);
		//#else
		w.message = label;
		//#endif
	}

	public static float yRot(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.17
		return e.getYRot();
		//#else
		return e.yRot;
		//#endif
	}

	public static float xRot(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.17
		return e.getXRot();
		//#else
		return e.xRot;
		//#endif
	}

	public static void setYRot(net.minecraft.world.entity.Entity e, float yaw) {
		//#if MC >= 1.17
		e.setYRot(yaw);
		//#else
		e.yRot = yaw;
		//#endif
	}

	public static void setXRot(net.minecraft.world.entity.Entity e, float pitch) {
		//#if MC >= 1.17
		e.setXRot(pitch);
		//#else
		e.xRot = pitch;
		//#endif
	}

	/** Holds a key mapping down or lets go of it (1.14 has no setDown: its key's state is set instead). */
	public static void setDown(net.minecraft.client.KeyMapping mapping, boolean down) {
		//#if MC >= 1.15
		mapping.setDown(down);
		//#else
		net.minecraft.client.KeyMapping.set(com.mojang.blaze3d.platform.InputConstants.getKey(mapping.saveString()), down);
		//#endif
	}

	/** Leaves the world (1.13), then shows {@code screen}: the quit button's own two steps. */
	public static void clearLevelOld(Minecraft mc, net.minecraft.client.gui.screens.Screen screen) {
		//#if MC < 1.14
		if (mc.level != null) {
			mc.level.disconnect();
		}
		mc.connect((net.minecraft.client.multiplayer.MultiPlayerLevel) null);
		mc.setScreen(screen);
		//#endif
	}

	/** Puts one model part where another is (1.13's parts can't copy themselves). */
	public static void copyPart(net.minecraft.client.model.geom.ModelPart to, net.minecraft.client.model.geom.ModelPart from) {
		to.x = from.x;
		to.y = from.y;
		to.z = from.z;
		to.xRot = from.xRot;
		to.yRot = from.yRot;
		to.zRot = from.zRot;
	}

	/** A screen's title (1.13 screens have none). */
	public static net.minecraft.network.chat.Component titleOf(net.minecraft.client.gui.screens.Screen screen) {
		//#if MC >= 1.14
		return screen.getTitle();
		//#else
		return empty();
		//#endif
	}

	/** Closes an AutoCloseable (a NativeImage, a texture) without naming its close(); 1.13's isn't named. */
	public static void closeQuietly(Object closeable) {
		if (closeable instanceof AutoCloseable) {
			try {
				((AutoCloseable) closeable).close();
			} catch (Exception ignored) {
				// Nothing to do about it.
			}
		}
	}

	/** An entity's position (the getters came with 1.15). */
	public static double x(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.15
		return e.getX();
		//#else
		return e.x;
		//#endif
	}

	public static double y(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.15
		return e.getY();
		//#else
		return e.y;
		//#endif
	}

	public static double z(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.15
		return e.getZ();
		//#else
		return e.z;
		//#endif
	}

	public static boolean removed(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.17
		return e.isRemoved();
		//#else
		return e.removed;
		//#endif
	}

	/** Where the entity was last frame is where it is now (no smoothing from an old spot). */
	public static void settle(net.minecraft.world.entity.Entity e) {
		//#if MC >= 1.17
		e.setOldPosAndRot();
		//#else
		//#if MC >= 1.15
		e.xo = e.getX();
		e.yo = e.getY();
		e.zo = e.getZ();
		e.xOld = e.getX();
		e.yOld = e.getY();
		e.zOld = e.getZ();
		//#else
		e.xo = e.x;
		e.yo = e.y;
		e.zo = e.z;
		e.xOld = e.x;
		e.yOld = e.y;
		e.zOld = e.z;
		//#endif
		e.yRotO = e.yRot;
		e.xRotO = e.xRot;
		//#endif
	}

	public static net.minecraft.world.entity.player.Inventory inventory(net.minecraft.world.entity.player.Player p) {
		//#if MC >= 1.17
		return p.getInventory();
		//#else
		return p.inventory;
		//#endif
	}

	/** A green speaker (for players talking in voice chat). */
	public static net.minecraft.network.chat.MutableComponent speakerBadge() {
		//#if MC >= 1.16
		net.minecraft.network.chat.MutableComponent speaker = arcticBadge();
		speaker = literal("").withStyle(speaker.getStyle());
		return speaker.withStyle(style -> style.withColor(net.minecraft.network.chat.TextColor.fromRgb(SPEAKING_COLOR)));
		//#else
		return literal("").withStyle(net.minecraft.ChatFormatting.GREEN);
		//#endif
	}

	private static final int SPEAKING_COLOR = 0x86EFAC;
}
