package com.arcticlauncher.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.arcticlauncher.client.Lang;
/** Arctic Client settings, in {@code config/arctic.json}. */
public final class ClientConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int HUD_VERSION = 2;

	/** Show Arctic looks (skins and capes) at all. */
	public boolean showCosmetics = true;
	/** Animated capes stay on their first frame on your screen (everyone's, not just yours). */
	public boolean reduceCapeMotion;
	/** Ids of animated preset capes you turned "Animate" off for (their still image is worn). */
	public Set<String> capeStill = new HashSet<String>();
	/** Players whose Arctic look you chose to hide (UUID strings). */
	public Set<String> hiddenPlayers = new HashSet<String>();
	/** Menu style id (see {@code Style}). */
	public String style = "arctic";
	/** Custom accent RGB/ARGB (0 = use the active style's default accent). */
	public int customAccent;
	/** When the launcher's style choice was last applied (its timestamp). */
	public long styleFromLauncher;
	/** Arctic's loading screen instead of Minecraft's red one, at startup and while resource packs reload (1.18.2 and newer). */
	public boolean arcticLoadingScreen = true;
	/** A captured panorama's folder shown behind the title screen ("" = the default title background). */
	public String titlePanorama = "";
	/** When the launcher's title panorama choice was last applied (its timestamp). */
	public long titlePanoramaFromLauncher;
	/** Title background preference: 0 = Panorama, 1 = Arctic Night Sky, 2 = Vanilla. */
	public int titleBackgroundMode;
	public static final int TITLE_BG_PANORAMA = 0;
	public static final int TITLE_BG_BACKDROP = 1;
	public static final int TITLE_BG_VANILLA = 2;
	/** Show the spinning 360° panorama behind glassy Arctic menus outside a world. */
	public boolean menuPanorama = true;
	/** HUD widget id → placement. */
	public Map<String, HudSlot> hud = new LinkedHashMap<String, HudSlot>();
	/** Bumped whenever {@link #hud} is replaced or cleared (the HUD keeps its slots looked up until then). Not saved. */
	public transient int hudEpoch;

	/** The HUD's slots were cleared or replaced. */
	public void hudChanged() {
		hudEpoch++;
	}
	/** Layout format of {@link #hud}; older layouts are reset. */
	public int hudVersion = HUD_VERSION;
	/** Features: Fullbright (on/off), and the keys (Minecraft key names). */
	public boolean fullbright;
	public volatile boolean connectedGlass = true;
	/** Clear glass: how much of the white streaks and flecks in the glass texture stays, 0 (clear) to 100 (as vanilla). Joined neighbours lose their shared border either way. */
	public static final int CLEAR_GLASS_LINES = 25;
	public volatile int clearGlassLines = CLEAR_GLASS_LINES;
	/** With Fullbright: the client's light engine does no work (faster). Takes effect when you rejoin a world. */
	public boolean fullbrightSkipLight;
	public boolean zoomEnabled = true;
	public boolean freelookEnabled = true;
	public static final int FREELOOK_TOGGLE = 1;
	public int freelookMode; // Hold (0), Toggle (1)
	/** Freelook only: mouse (and stick) movement up/down is reversed on the freelook camera. */
	public boolean freelookInvertVertical;
	/** Freelook only: mouse (and stick) movement left/right is reversed on the freelook camera. */
	public boolean freelookInvertHorizontal;
	/** Riding a boat, your real look direction turns all the way round (vanilla stops it 105 degrees either side of the boat). */
	public boolean boatRotation = true;
	public String zoomKey = "key.keyboard.c";
	/** OptiFine-style smooth (cinematic) camera while zoomed. */
	public boolean zoomSmoothCamera = true;
	/** How fast the mouse turns while zoomed, in percent of the automatic amount (50, 75, 100, 150). */
	public int zoomSensitivity = 100;
	/** The F3 screen with colored labels and values (see DebugStyle). */
	public boolean debugStyle;
	/** Groups of F3 lines left out (a bit for each of DebugStyle.GROUPS). */
	public int debugHidden;
	/** The F3 screen text size in percent (100 = the game's). */
	public int debugScale = 100;
	/** Colors (indexes of DebugStyle.COLORS) for the F3 screen's labels and values. */
	public int debugLabelColor = 2;
	public int debugValueColor = 0;
	/** How the zoom moves in and out: an index into {@link #ZOOM_CURVES}. */
	public int zoomAnimation = 2;
	/** How long zooming in or out takes, in milliseconds (0: at once). */
	public int zoomDurationMs = 250;
	/** How far zoom goes when the key is pressed, as a magnification (4 = 4x). */
	public float zoomLevel = 4f;
	/** How much each wheel notch changes the zoom while zooming, in percent. */
	public int zoomScrollPercent = 20;
	public static final int ZOOM_SCROLL_MIN = 5;
	public static final int ZOOM_SCROLL_MAX = 50;
	/** The scroll wheel eases to its new zoom level instead of jumping. */
	public boolean zoomSmoothScroll = true;
	public static final String[] ZOOM_CURVES = {"mods.zoom_curve.instant", "mods.zoom_curve.linear", "mods.zoom_curve.ease_out", "mods.zoom_curve.ease_in_and_out", "mods.zoom_curve.snappy"};
	/** The Compass widget's middle tick (ARGB; 0 = the menu's accent color). */
	public int compassPointer;
	public String freelookKey = "key.keyboard.left.alt";
	/** Snaplook: hold the key to see yourself from the front (the player keeps looking where they were). */
	public boolean snaplookEnabled;
	public String snaplookKey = "key.keyboard.unknown";
	public String snaplookBackKey = "key.keyboard.unknown";
	public static final int SNAPLOOK_BACK = 1;
	public static final int SNAPLOOK_TOGGLE = 1;
	public int snaplookView; // Front (0), Back (1)
	public int snaplookMode; // Hold (0), Toggle (1)
	public String fullbrightKey = "key.keyboard.unknown";
	/** Keys that switch a feature on and off, by the feature's id in the Mods list (unbound ones are left out). */
	public Map<String, String> toggleKeys = new LinkedHashMap<String, String>();
	/** Keys that turn a resource pack on and off, by the pack's file name. Several packs may share a key. */
	public Map<String, String> packKeys = new LinkedHashMap<String, String>();
	/** Keys that turn every pack of a resource pack group on and off, by the group's name in lower case. */
	public Map<String, String> packGroupKeys = new LinkedHashMap<String, String>();
	/** Opens the emote wheel. */
	public String emoteKey = "key.keyboard.b";
	/** The emote wheel stays open while its key is held (let go to play); off: press to open, click to play. */
	public boolean emoteWheelHold = true;
	/** The camera goes to third person while your own emote plays, so you see it. */
	public boolean emoteThirdPerson = true;
	/** Streamer mode: your name, skin and the server are hidden on your screen. */
	public boolean streamerMode;
	/** What your name shows as in streamer mode. */
	public String streamerName = Lang.t("hud.streamer");
	/** Switches streamer mode. */
	public String streamerKey = "key.keyboard.unknown";
	/** Drops a waypoint where you stand. */
	public String waypointKey = "key.keyboard.unknown";
	/** Starts, stops and clears the stopwatch widget. */
	public String stopwatchKey = "key.keyboard.unknown";
	/** Hold to talk (voice chat in push-to-talk mode). */
	public String voiceKey = "key.keyboard.v";
	/** Press sprint/sneak once to keep sprinting/sneaking. */
	public boolean toggleSprint;
	public boolean toggleSneak;
	/** Hotbar scroll stops on slot 1 and slot 9 instead of wrapping (the game's own wrap when off). */
	public boolean hotbarScrollStop;
	/** View: chat timestamps, stacked repeats, lower fire, no rain. */
	public boolean chatTimestamps;
	/** Chat Heads: show the sender's player head next to chat messages. */
	public boolean chatHeads;
	/** Copy real in-game chat using the timestamp/copy target or Shift + right-click. */
	public boolean chatCopy = true;
	public boolean chatStack = true;
	/** Chat lines that say your name are marked, with a soft ping. */
	public boolean chatMentions = true;
	/** Extra comma-separated nicknames/words that also trigger a mention ping. */
	public String chatMentionWords = "";
	/** Mention ping sound style: 0 Orb, 1 High chime, 2 Soft, 3 Off (highlight only). */
	public int chatMentionSound = 0;
	/** Mention ping volume (0-100%). */
	public int chatMentionVolume = 80;
	public boolean lowFire;
	/** 1.7 animations (1.8.9): the sword swings while you block; food and bows swing too; the bow stretches the 1.7 way; sneaking is smooth. */
	public boolean oldBlockHit;
	public boolean oldUseSwing;
	public boolean oldBow;
	public boolean oldSneak;
	/** 1.7 item position: how flat items sit in the hand, in first and in third person (1.8.9). */
	public boolean oldItemPosition;
	public boolean oldThirdPerson;

	/**
	 * 1.7 Animations is on: any of its parts is. What has no switch of its own follows this: armor flashes
	 * red with its wearer when hit, as in 1.7 (1.8 left armor out of the flash).
	 */
	public boolean oldAnimations() {
		return oldBlockHit || oldUseSwing || oldBow || oldSneak || oldItemPosition || oldThirdPerson;
	}
	public boolean clearWeather;
	/** Motion blur, and how strong (1 low to 4 max). */
	public boolean motionBlur;
	public int motionBlurStrength = 2;
	/** How strong the blur is, 0 to 100 (the camera blur; the strength above is for the blend used under VulkanMod). */
	public int motionBlurAmount = 35;
	/** Which movement is blurred: 0 turning the view and walking toward or away from what you look at, 1 turning only, 2 moving only. */
	public int motionBlurMode;
	/** Dropped items lie flat on the ground and tumble as they fall. */
	public boolean itemPhysics;
	/** Fancy style: smooth font and smooth rounded shapes. */
	public boolean fancy;
	/** The smooth font keeps its anti-aliased (in-between shade) edges; off = every pixel fully on or off. */
	public boolean fontAntialias;
	/** How big the Mods screen tiles are: 0 small, 1 medium, 2 big (default). */
	public int modTileSize = TILE_BIG;
	/**
	 * The tile size was picked in Settings (or the old default was already moved to Big). False in a file saved while
	 * Medium was the default: {@link #fillDefaults()} then turns an unpicked Medium into Big once.
	 */
	public boolean modTileSizeChosen;
	public static final int TILE_MEDIUM = 1;
	public static final int TILE_BIG = 2;
	/** Cleared "new" dots: "feature@version" per feature, "#new@version" for the New category (a new release shows them again). */
	public java.util.List<String> seenNew = new java.util.ArrayList<String>();
	/** A smiley button at the end of the chat line opens a box of symbols. */
	public boolean emojiButton = true;
	/** Your own name tag shows above your head in third person (the game leaves it out). */
	public boolean ownNametag = true;
	/** Players with an OptiFine cape (and none of Arctic's) show it, without OptiFine. */
	public boolean optifineCapes = true;
	/** The ping in milliseconds after each name in the player list. */
	public boolean tabPing = true;
	/** The view does not tilt and shake when you take damage. */
	public boolean noHurtCam;
	/** Dynamic FPS: a lower frame rate limit while the game isn't in use. */
	public boolean dynamicFps = true;
	/** The limit in another window (0 = none). */
	public int dynFpsUnfocused = 15;
	/** The limit after {@link #dynFpsIdleSeconds} with nothing moving (0 = none). */
	public int dynFpsIdle = 30;
	public int dynFpsIdleSeconds = 60;
	/** The limit while a menu is open in the game (0 = none). */
	public int dynFpsMenu = 60;
	/** Digits after the point in the XYZ widget (0 = whole blocks). */
	public int coordDecimals;
	/** Lit TNT shows its seconds left above it. */
	public boolean tntTimer;
	public boolean totemCounter;
	public boolean totemCounterChat = true;
	public boolean totemCounterNametag = true;
	public boolean totemCounterSelf;
	public boolean autoEnableInstalledPacks = true;
	/** Screens (inventory, chat, menus) stay open while standing in a nether portal. */
	public boolean portalScreens = true;
	/** The Arctic badge in front of Arctic players' name tags too (it is always in the player list). */
	public boolean badgeNametags = true;
	/** Where the badge shows: 0 the player list and name tags, 1 the player list only, 2 name tags only. */
	public int badgeWhere;
	/** The badge only on other players, not on you. */
	public boolean badgeOthersOnly;
	/** Render custom nametag colors and badge/name animations on Arctic players. */
	public boolean customNametags = true;
	/** Animate badge shine and animated name colors (pulse, shine, rainbow, wave). */
	public boolean customNametagAnimations = true;
	/** Hide the Paper Doll HUD when standing still, like Minecraft Bedrock. */
	public boolean paperDollOnlyMoving = false;
	/** Keep PvP/server team colors on player names while still showing custom Arctic badges and animations. */
	public boolean keepTeamNametagColors = true;
	/** Dynamic FOV: the view no longer widens with speed (sprinting, speed potions, flying). */
	public boolean fovNoSpeed;
	/** Dynamic FOV: drawing a bow no longer narrows the view. */
	public boolean fovNoBow;
	/** The Arctic watermark: corner (0 bottom left, 1 bottom right, 2 top left, 3 top right), size (index into Watermark.SIZES), opacity (0 faint to 2 strong), and the version after it. */
	public boolean shinyPots;
	/** Team View: players on your scoreboard team are outlined through walls. */
	public boolean teamView;
	/** 2D Items: dropped items are flat sprites that face you. */
	public boolean items2d;
	/** Item Scale: resize dropped items (0.5x to 3.0x), globally or per-item. */
	public boolean itemScale;
	public double itemScaleFactor = 1.5;
	public String itemScaleCustom = "";
	public int watermarkCorner;
	public int watermarkSize = 1;
	public int watermarkOpacity;
	public boolean watermarkVersion;
	/** "ARCTIC" beside the snowflake, and the color of that text (ARGB; the opacity setting applies on top). */
	public boolean watermarkName;
	public int watermarkColor = 0xFFFFFFFF;
	public boolean watermarkInGame = true;
	public boolean watermarkInMenus = true;
	/** Dim the watermark while the chat box is open so it doesn't obscure chat input. */
	public boolean watermarkDimInChat = true;
	/** Active Music HUD ("Now Playing"): 0 = Card, 1 = Bar. */
	public int musicStyle;
	public boolean musicArt = true;
	public boolean musicArtist = true;
	public boolean musicProgress = true;
	public boolean musicSpotifyOnly;
	/** Keybinds for controlling the active media player from inside Minecraft. */
	public String musicPlayPauseKey = "key.keyboard.unknown";
	public String musicNextKey = "key.keyboard.unknown";
	public String musicPrevKey = "key.keyboard.unknown";
	/** 1.8.9 - 1.12.2: vertex buffers were switched on once (they're off in Minecraft's defaults). */
	public boolean legacyVboOn;
	/** 1.8.9 - 1.12.2: the brightness slider value from before Fullbright raised it (negative: not recorded). */
	public float legacyGammaBefore = -1f;
	/** The pause menu's leave button needs a second click. */
	public boolean confirmLeave = true;
	/** Minimap sizes (GUI pixels) and how many blocks across it can show. */
	public static final int[] MINIMAP_SIZES = {64, 96, 128};
	public static final int[] MINIMAP_ZOOMS = {32, 64, 96, 128};
	/** Minimap: shown size (GUI pixels), blocks across, round, turning with you, other players, coordinates under it. */
	public int minimapSize = 96;
	public int minimapZoom = 64;
	public boolean minimapRound;
	public boolean minimapRotate;
	public boolean minimapPlayers = true;
	public boolean minimapCoords = true;
	/** After a disconnect, join the same server again by itself (after {@link #reconnectSeconds}). */
	public boolean autoReconnect;
	public int reconnectSeconds = 5;
	/** The wait in milliseconds (0.1 s and up); 0 means "use {@link #reconnectSeconds}" from older settings. */
	public int reconnectMillis;
	/** Tries in a row before auto-reconnect gives up. */
	public int reconnectTries = 5;

	/** How long to wait before rejoining, in milliseconds. */
	public int reconnectDelayMillis() {
		return reconnectMillis > 0 ? reconnectMillis : Math.max(100, reconnectSeconds * 1000);
	}
	/** The address last joined with Direct Connection (the field starts with it, as in vanilla). */
	public String lastDirect = "";
	/** Tier tags: players' PvP tiers by their names (Tiers.SOURCES[tierSource]; tierMode "" = their best). */
	public boolean tierTags = true;
	public int tierSource;
	public String tierMode = "";
	public boolean tierNametags = true;
	public boolean tierTab = true;
	/** Other players' ping in front of their name tag ("48ms | Steve"). */
	public boolean pingNametags;
	/** Your own row in the player list pulses so it's easy to find. */
	public boolean tabGlowSelf;
	/** Playing with a game controller. */
	public com.arcticlauncher.client.controller.Controller.Settings controller = new com.arcticlauncher.client.controller.Controller.Settings();
	/** SOCKS5 proxy for server connections and Arctic's web requests. */
	public ProxyConfig proxy = new ProxyConfig();
	/** When the launcher's proxy choice was last applied (its timestamp). */
	public long proxyFromLauncher;
	public CrosshairConfig crosshair = new CrosshairConfig();
	/** Keys that send a message or command. */
	public java.util.List<QuickMessage> quickMessages = new java.util.ArrayList<QuickMessage>();
	/** Player menu: its key, while the crosshair is on another player, opens a wheel of things to do with them. */
	public boolean playerMenu = true;
	public String playerMenuKey = "key.mouse.middle";
	/** Your own entries on the player menu (a name and a command). A config from before the menu gets the defaults; an emptied list stays empty. */
	public java.util.List<PlayerAction> playerActions = com.arcticlauncher.client.feature.PlayerActions.defaults();
	/** Say this when a minigame ends (Auto GG). */
	public boolean autoGg;
	public String autoGgMessage = "gg";
	/** The last Quickplay command, for Play again. */
	public String quickplayLast = "";
	/** Auto Respond: answers sent when a chat line contains a trigger. */
	public boolean autoReply;
	/** Chat Mute: players whose lines never show, and words that hide a line (comma-separated). */
	public String chatMuted = "";
	/** Timestamp spelling: 12-hour clock, AM/PM, seconds, [brackets], bold, italic. */
	public boolean chatStamp12h;
	public boolean chatStampAmPm;
	public boolean chatStampSeconds;
	public boolean chatStampBrackets = true;
	public boolean chatStampBold;
	public boolean chatStampItalic;
	/** Keep the chat lines when you disconnect or change server. */
	public boolean chatKeep;
	public boolean chatPersistent = true;
	/** While you host a world in Arctic Launcher's play together, the world you're in opens to LAN by itself. */
	public boolean lanAuto = true;
	/** Friends who play offline can join the world through Play Together, an invite or a code. */
	public boolean allowOfflineFriends = true;
	/** Brackets around the crosshair while a creature is within hit reach. */
	public boolean rangeIndicator;
	/** Items you pick up are listed on the HUD for a moment. */
	public boolean pickupFeed;
	/** A key in an inventory sorts the container under the mouse. */
	public boolean inventorySort;
	/** Show clickable Sort / Take All / Deposit All / Drop All buttons beside chests and inventories. */
	public boolean inventoryQuickButtons = true;
	/** Allow bulk Take All / Deposit All / Drop All on multiplayer servers (slowed to 1 click per 3 ticks). */
	public boolean inventoryQuickButtonsMp;
	/** The game key name that sorts ("key.keyboard.r"). */
	public String inventorySortKey = "key.keyboard.r";
	/** Hide the chat lines on screen (messages still arrive, the history keeps them). */
	public boolean chatOff;
	/** Hide titles: the big title and subtitle never show. */
	public boolean hideTitles;
	/** Title Fixer: a title or subtitle too wide for the screen is shrunk to fit (on unless turned off). */
	public boolean titleFixer = true;
	/** Sound Changer: single sounds quieter or louder. */
	public boolean soundChanger;
	public java.util.List<SoundRule> soundRules = new java.util.ArrayList<SoundRule>();
	/** Stacking: only lines within this many seconds of each other, and not blank lines or dividers. */
	public boolean chatStackTimed;
	public int chatStackSeconds = 10;
	public boolean chatStackIgnoreBlank;
	public boolean chatStackIgnoreBreak;
	public String chatHiddenWords = "";
	/** The Items widget's list: item id (or part of it), optionally ":Label", separated by commas. */
	public String countedItems = "totem_of_undying:Totems, ender_pearl:Pearls, golden_apple:Gapples";
	public java.util.List<AutoReply> autoReplies = new java.util.ArrayList<AutoReply>();
	/** {x} {y} {z}... also work in chat you type. */
	public boolean chatPlaceholders = true;
	/** Scoreboard: its red numbers, its dark background, or none of it. */
	public boolean scoreboardNumbers = true;
	public boolean scoreboardBackground = true;
	public boolean scoreboardHidden;
	/** Block outline color (ARGB, 0 = the game's) and thickness (1 = the game's). */
	public int outlineColor;
	public float outlineWidth = 1f;
	/** Translucent filled highlight over the targeted block. */
	public boolean blockOverlay;
	public int blockOverlayColor = com.arcticlauncher.client.feature.BlockOverlay.DEFAULT_COLOR;
	public int blockOverlayOpacity = com.arcticlauncher.client.feature.BlockOverlay.DEFAULT_OPACITY;
	public boolean blockOverlayChroma;
	/** The tint on hurt mobs and players (RGB, 0 = the game's red). */
	public int hitColor;
	/** Damage Tint: the screen takes this color for a moment when you're hurt. */
	public boolean damageTint;
	public int damageTintColor = 0xE11D48;
	/** 0.05 to 1: how strong the tint is right after the hit. */
	public double damageTintStrength = 0.4;
	/** Time of day on your screen (ticks, 6000 = noon), or -1 for the server's. */
	public int timeLock = -1;
	/**
	 * What those were set to when they were last switched off (0 / -1: never),
	 * so switching them back on brings back the player's choice.
	 */
	public int outlineColorOff;
	public float outlineWidthOff;
	public int hitColorOff;
	public int timeLockOff = -1;
	/** A pop-up when armor or the held tool is about to break. */
	public boolean durabilityWarning = true;
	/** Warn (and block) at or below this percent of durability left; 10 in a file saved before it was a setting. */
	public int durabilityPercent = 10;
	/** Also cancel mining / attacking / using the held tool or weapon below the threshold. Off unless chosen. */
	public boolean durabilityBlockUse;
	/** Old "diamond / netherite only" switch; {@link #fillDefaults()} turns it into {@link #durabilityTiers} and clears it. */
	public boolean durabilityDiamondOnly;
	/** 0: watch by type and material below; 1: watch only {@link #durabilityItems} (see DurabilityWatch.MODE_*). */
	public int durabilityMode;
	/** Item types watched (DurabilityWatch.TYPES); empty means every type. */
	public java.util.List<String> durabilityTypes = new java.util.ArrayList<String>();
	/** Material tiers watched (DurabilityWatch.TIERS); empty means every material. */
	public java.util.List<String> durabilityTiers = new java.util.ArrayList<String>();
	/** Registry paths ("diamond_pickaxe") of the items watched in chosen-items mode. */
	public java.util.List<String> durabilityItems = new java.util.ArrayList<String>();
	/**
	 * Combat Feedback as a whole (the Mods tile): the marker, the sounds and the low-health warning.
	 * Null in a file saved before the tile had its own switch. {@link #fillDefaults()} then turns it on
	 * when the marker, a hit or kill sound, or the low-health warning was already in use, so that
	 * behaviour stays. After that it is whatever the tile was last set to.
	 */
	public Boolean combatFeedback;
	/** A marker where you aim when you hit. A sub-option of {@link #combatFeedback}. */
	public boolean hitMarker;
	public int hitMarkerColor = 0xFFFFFFFF;
	/** Sound for a hit / a kill: 0 off, 1 ding, 2 orb, 3 level-up. */
	public int hitSound;
	public int killSound;
	/** Client-side kill visual effect (see {@code KillEffects.EFFECTS}): 0 off, 1..6 effects. */
	public int killEffect;
	public int killEffectColor = 0xFF5CE1E6;
	/** Effect particle scale/density in percent (50-200). */
	public int killEffectIntensity = 100;
	/** When true, kill effect and custom kill song trigger only when killing a player. */
	public boolean killEffectPlayersOnly;
	/** Custom track in {@code kill-sounds/}: "" built-in, "*" random track, else exact filename. */
	public String killSong = "";
	public int killSongVolume = 80;
	/** Maximum playback seconds per kill (0 plays the whole track). */
	public int killSongSeconds = 8;
	public boolean lowHealthWarning;
	/** The warning starts at this many hearts or fewer. */
	public int lowHealthHearts = 3;
	public boolean lowHealthBeep = true;
	/** Locked inventory slots (see SlotLocks): off by default; the key is held while clicking a slot. */
	public boolean slotLocks;
	public String slotLockKey = "key.keyboard.left.alt";
	public int[] lockedSlots = new int[0];
	/** Ctrl+F in a chest or the inventory searches its items by name (see InventorySearch). */
	public boolean containerSearch;
	/** Shulker Peek: hover a shulker box to see inside it. */
	public boolean shulkerPeek;
	/** How Shulker Peek shows: 0 while hovering, 1 while Shift is held (see ContainerPeek). */
	public int shulkerPeekMode = 1;
	/** The key that shows the packed preview while held (see ContainerPeek). */
	public String shulkerPeekKey = "key.keyboard.left.shift";
	/** Held with it, the preview shows every slot. */
	public String shulkerPeekFullKey = "key.keyboard.left.alt";
	/** Held Item: where your hands and the item in them sit in first person (see HeldItemTweak). */
	public boolean heldItem;
	/** Low Shield: lowers shields in first person so they block less of your view. */
	public boolean lowShield;
	/** How far to lower shields (5-60, in hundredths of a block). */
	public int lowShieldHeight = 25;
	/** Hide Mojang / vanilla toast pop-ups (each category is opt-in; unverified chat warning is hidden by default). */
	public boolean hideToasts = true;
	public boolean hideUnverifiedChatToast = true;
	public boolean hideTutorialToasts;
	public boolean hideRecipeToasts;
	public boolean hideAdvancementToasts;
	public boolean hideNarratorToast;
	public boolean hideSystemToasts;
	/** Show only the effect icon and timer in the Effects HUD widget. */
	public boolean effectsCompact;
	/** Show a duration progress bar under each effect in the Effects HUD widget. */
	public boolean effectsBars;
	/** Fast Server Pings: parallelizes server list pings and caches results (SWR) for instant refreshes. */
	public boolean fastServerPings = true;
	public int heldX;
	public int heldY;
	public int heldZ;
	public int heldScale = 100;
	/** Particle Control: keep only this share (percent) of the particles. */
	public boolean particleControl;
	public int particleAmount = 50;
	public boolean hideOwnPotionParticles;
	public boolean hideOtherPlayersPotionParticles;
	/** Particle kinds switched off (bit per {@code ParticleKinds.LABELS} entry). */
	public int particleOff;
	/** The search shortcut (see {@code SearchKey}): Ctrl+K unless rebound. */
	public String searchKey = "ctrl+key.keyboard.k";
	/** The search (command palette) for mods, servers, friends. */
	public boolean commandPalette = true;

	/** The Menu Editor: an Edit Menu button on the title and pause screens, and the changes made with it. */
	public boolean menuEditor;
	/** Show a compact pencil icon on Title and Pause screens to open the Menu Editor quickly. */
	public boolean menuEditorPencil;
	/** Corner for the quick-edit pencil icon: 0 = Top Left, 1 = Top Right, 2 = Bottom Left, 3 = Bottom Right. */
	public int menuEditorCorner;
	/** What was changed on each menu ("title", "pause"), by button (see MenuCustomizer). */
	public Map<String, Map<String, MenuTweak>> menuButtons = new LinkedHashMap<String, Map<String, MenuTweak>>();
	/** Saved menu layouts, by name. */
	public Map<String, Map<String, Map<String, MenuTweak>>> menuLayouts = new LinkedHashMap<String, Map<String, Map<String, MenuTweak>>>();
	/** Saturation (the hidden part of hunger) drawn on the hunger bar. */
	public boolean saturationBar;
	/** Every entity's hitbox box drawn (like F3+B), from one switch. */
	public boolean hitboxes;
	/** Chunk Borders: the chunk edges as lines, like F3+G in one click. */
	public boolean chunkBorders;
	/** Light Overlay: markers on the ground where hostile mobs can spawn (red now, yellow at night, green safe). */
	public boolean lightOverlay;
	/** How far around you it marks, in blocks (4 to 32). */
	public int lightRange = 16;
	/** 0 colored squares, 1 crosses, 2 the block light as a number. */
	public int lightStyle;
	/** Also mark the safe (green) blocks. */
	public boolean lightShowSafe = true;
	/** Key that switches the overlay on and off. */
	public String lightKey = "key.keyboard.unknown";
	/** Mob Size: creatures other than players drawn at this scale (0.25 to 3). */
	public boolean mobSize;
	/** Fog: stretch (1 to 10 times) or remove the fog. */
	public boolean fog;
	/** Scrollable Tooltips: a tooltip taller than the screen moves with the mouse wheel. */
	public boolean tooltipScroll;
	public boolean enchantDescriptions;
	public int enchantDescriptionStyle;
	public boolean enchantDescriptionsShiftOnly;
	public boolean enchantDescriptionsAllItems;
	/** Fuel Info: furnace, smoker, blast furnace and brewing stand hovers (see FuelInfo). */
	public boolean fuelInfo = true;
	/** Fuel Info: how many items a fuel smelts, in its tooltip. */
	public boolean fuelInfoTooltip = true;
	/** Chest Counter: side panel showing total item counts inside open containers. */
	public boolean containerCounter;
	/** Chest Counter: show counts in stacks (e.g. 54s+12) instead of raw totals. */
	public boolean containerCounterStacks;
	public boolean armorHider;
	public boolean hideHelmet = true;
	public boolean hideChestplate = true;
	public boolean hideLeggings = true;
	public boolean hideBoots = true;
	public boolean showArmorWhenHit;
	/** Set once the player explicitly toggles showArmorWhenHit (or after the default-off migration). */
	public boolean showArmorWhenHitChosen;
	public double showArmorSeconds = 2.0;
	/** Glint Colorizer: the enchant shimmer color (0 = the game's purple). */
	public int glintColor;
	public int glintColorOff;
	public boolean fogOff;
	public double fogScale = 3.0;
	/** Smooth Skies: sky and void fixes (on by default), each part with its own switch. */
	public boolean smoothSkies = true;
	public boolean skyFixClipping = true;
	public boolean skyLowerVoid = true;
	public boolean skySmoothFog = true;
	public boolean skyClear;
	public boolean skyRemoveInVoid;
	public double mobSizeFactor = 1.5;
	/** A pop-up with your coordinates when you die. */
	public boolean deathNotice = true;
	/** New screenshots go straight onto the clipboard. */
	public boolean copyScreenshots;
	/** Key that saves a high-resolution screenshot ("key.keyboard.unknown" = not bound). */
	public String hiresScreenshotKey = "key.keyboard.unknown";
	/** High-res screenshot size, a {@code HiresScreenshot.Resolution} id: 1080p, 1440p, 4k or 8k. */
	public String hiresScreenshotResolution = "4k";
	/** The HUD is left out of high-res screenshots. */
	public boolean hiresScreenshotHideHud;
	/** The HUD style preset last applied to every widget (see HudStyles). */
	public String hudStyle = "clean";
	/** Waypoints drawn where they are in the world (not just on the Compass). */
	public boolean waypointsInWorld = true;
	/** Legacy setting, retained when reading old configs; never starts playback anymore. */
	public boolean replayAutoExport;
	/** Encode the game framebuffer while playing, alongside the independent 3D recording. */
	/** The whole replay system: instant clips, recordings and gameplay video. Applies from the next world join. */
	public boolean replayEnabled;
	public boolean replayVideoEnabled;
	/** Automatically apply the server resource pack recorded with a replay. */
	public boolean replayServerPacks = true;
	public int replayVideoHeight = 720;
	public int replayVideoFps = 30;
	/** Saves only the recent rolling window, independently of manual recording. */
	public String replayKey = "key.keyboard.f9";
	public String replayRecordKey = "key.keyboard.f10";
	/** How far back instant 3D and video clips reach (seconds). */
	public int clipSeconds = 30;
	/** Chat lines the game keeps to scroll back through (the game's own is 100). */
	public int chatHistory = 10_000;
	/** Type ":heart:" and it sends the symbol. */
	public boolean chatEmoji = true;
	/** NBT Autocomplete: suggest NBT tags (and some values) while typing them in a command. */
	public boolean nbtAutocomplete = true;
	/** A translate button on chat messages (chat open, under the mouse). */
	public boolean chatTranslate = true;
	/** Language to translate into, a Google code ("de", "zh-CN"); "" follows the game's language. */
	public String chatTranslateTarget = "";
	/** 0: the translation replaces the message (click for the original); 1: it shows on a line under it. */
	public int chatTranslateMode;
	/** The translate button also shows on server and system messages (no player name in front). */
	public boolean chatTranslateServerMessages = true;
	/** Optional translation URL override. Blank uses the launcher’s Arctic server (/v1/translate). */
	public String chatTranslateEndpoint = "";
	/** Saved chat filters (the History tab and the filtered-chat HUD widget). */
	public java.util.List<ChatFilter> chatFilters = new java.util.ArrayList<ChatFilter>();
	/** The filter the filtered-chat widget shows (a name from {@link #chatFilters}). */
	public String chatFeedFilter = "";
	/** Config field names explicitly changed by the user (preserved across future default changes). */
	public java.util.Set<String> explicit = new java.util.LinkedHashSet<String>();

	private transient File file;
	private transient java.util.Map<String, com.google.gson.JsonElement> baseline;

	public static ClientConfig load(File configDir) {
		File file = new File(configDir, "arctic.json");
		ClientConfig config = file.isFile() ? read(file) : null;
		if (config == null && file.isFile()) {
			// Keep the damaged file for recovery; the next save must not overwrite it.
			quarantine(file);
		}
		if (config == null) {
			File bak = new File(configDir, "arctic.json.bak");
			config = bak.isFile() ? read(bak) : null;
		}
		if (config == null) {
			config = new ClientConfig();
		}
		config.file = file;
		int hudFrom = config.hudVersion;
		config.fillDefaults();
		if (hudFrom < HUD_VERSION && file.isFile()) {
			// The layout was just reset for the new HUD version: keep the old file once.
			try {
				File keep = new File(configDir, "arctic.json.hud-v" + hudFrom + ".bak");
				if (!keep.exists()) {
					Files.copy(file.toPath(), keep.toPath());
				}
			} catch (IOException e) {
				// best effort
			}
		}
		config.snapshotBaseline();
		return config;
	}

	/** Mark a config field as explicitly chosen by the user. */
	public synchronized void markExplicit(String key) {
		if (key != null && !key.isEmpty()) {
			if (explicit == null) {
				explicit = new java.util.LinkedHashSet<String>();
			}
			explicit.add(key);
		}
	}

	/** True when the user explicitly changed this config field (not just left at a default). */
	public synchronized boolean isExplicit(String key) {
		return explicit != null && key != null && explicit.contains(key);
	}

	/** Clear the explicit flag for one field (e.g. when resetting it to default). */
	public synchronized void clearExplicit(String key) {
		if (explicit != null && key != null) {
			explicit.remove(key);
		}
	}

	/** Clear all explicit flags (e.g. full reset to defaults). */
	public synchronized void clearAllExplicit() {
		if (explicit != null) {
			explicit.clear();
		}
	}

	private void snapshotBaseline() {
		try {
			if (explicit == null) {
				explicit = new java.util.LinkedHashSet<String>();
			}
			com.google.gson.JsonObject tree = GSON.toJsonTree(this).getAsJsonObject();
			java.util.Map<String, com.google.gson.JsonElement> snap = new java.util.HashMap<String, com.google.gson.JsonElement>();
			for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : tree.entrySet()) {
				String k = e.getKey();
				if (!"explicit".equals(k)) {
					snap.put(k, e.getValue());
				}
			}
			baseline = snap;
		} catch (RuntimeException ignored) {
			// best effort
		}
	}

	private void recordExplicitChanges() {
		if (explicit == null) {
			explicit = new java.util.LinkedHashSet<String>();
		}
		com.google.gson.JsonObject tree = GSON.toJsonTree(this).getAsJsonObject();
		java.util.Map<String, com.google.gson.JsonElement> next = new java.util.HashMap<String, com.google.gson.JsonElement>();
		for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : tree.entrySet()) {
			String k = e.getKey();
			if ("explicit".equals(k)) {
				continue;
			}
			com.google.gson.JsonElement v = e.getValue();
			next.put(k, v);
			if (baseline != null && !"hudVersion".equals(k) && !k.endsWith("Migrated") && !k.endsWith("Picked")) {
				com.google.gson.JsonElement prev = baseline.get(k);
				if (prev != null && !prev.equals(v)) {
					explicit.add(k);
				}
			}
		}
		baseline = next;
	}

	/** The parsed file, or null when it cannot be read, is blank or is not valid JSON for this class. */
	private static ClientConfig read(File file) {
		try {
			String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
			return GSON.fromJson(json, ClientConfig.class);
		} catch (IOException e) {
			return null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static void quarantine(File file) {
		try {
			Files.move(file.toPath(), new File(file.getParentFile(), "arctic.json.corrupt-" + System.currentTimeMillis()).toPath());
		} catch (IOException e) {
			// best effort
		}
	}

	/**
	 * Big tiles became the default. Small and Big were only ever saved by picking them, so they stay; Medium was the old
	 * default and could be either, so it becomes Big once. From then on the saved size is the player's choice.
	 */
	void migrateTileSize() {
		modTileSize = Math.max(0, Math.min(TILE_BIG, modTileSize));
		if (!modTileSizeChosen) {
			if (modTileSize == TILE_MEDIUM) {
				modTileSize = TILE_BIG;
			}
			modTileSizeChosen = true;
		}
	}

	/** Set from the Settings page: the player picked it, so no later migration touches it. */
	public void pickTileSize(int size) {
		modTileSize = Math.max(0, Math.min(TILE_BIG, size));
		modTileSizeChosen = true;
	}

	private void fillDefaults() {
		if (!showArmorWhenHitChosen) {
			showArmorWhenHit = false;
			showArmorWhenHitChosen = true;
		}
		if (titlePanorama == null) {
			titlePanorama = "";
		}
		// A file from before the setting has no value (the field keeps 10); a hand-edited one may be nonsense.
		durabilityPercent = com.arcticlauncher.client.feature.DurabilityWatch.clampPercent(durabilityPercent);
		if (durabilityTypes == null) {
			durabilityTypes = new java.util.ArrayList<String>();
		}
		if (durabilityTiers == null) {
			durabilityTiers = new java.util.ArrayList<String>();
		}
		if (durabilityItems == null) {
			durabilityItems = new java.util.ArrayList<String>();
		}
		durabilityMode = durabilityMode == com.arcticlauncher.client.feature.DurabilityWatch.MODE_ITEMS
				? com.arcticlauncher.client.feature.DurabilityWatch.MODE_ITEMS : com.arcticlauncher.client.feature.DurabilityWatch.MODE_TYPES;
		if (durabilityDiamondOnly) {
			// The old switch: diamond and netherite gear only.
			durabilityDiamondOnly = false;
			for (String tier : new String[] {"diamond", "netherite"}) {
				if (!durabilityTiers.contains(tier)) {
					durabilityTiers.add(tier);
				}
			}
		}
		if (hiddenPlayers == null) {
			hiddenPlayers = new HashSet<String>();
		}
		if (hud == null) {
			hud = new LinkedHashMap<String, HudSlot>();
		}
		if (toggleKeys == null) {
			toggleKeys = new LinkedHashMap<String, String>();
		}
		if (packKeys == null) {
			packKeys = new LinkedHashMap<String, String>();
		}
		if (packGroupKeys == null) {
			packGroupKeys = new LinkedHashMap<String, String>();
		}
		menuButtons = MenuTweak.cleaned(menuButtons);
		if (menuLayouts == null) {
			menuLayouts = new LinkedHashMap<String, Map<String, Map<String, MenuTweak>>>();
		}
		for (Map.Entry<String, Map<String, Map<String, MenuTweak>>> layout : menuLayouts.entrySet()) {
			layout.setValue(MenuTweak.cleaned(layout.getValue()));
		}
		if (style == null) {
			style = "arctic";
		}
		if (hudVersion < HUD_VERSION) {
			hud.clear();
			hudChanged();
			hudVersion = HUD_VERSION;
		}
		if (zoomKey == null) {
			zoomKey = "key.keyboard.c";
		}
		debugLabelColor = Math.max(0, Math.min(7, debugLabelColor));
		debugValueColor = Math.max(0, Math.min(7, debugValueColor));
		zoomAnimation = Math.max(0, Math.min(ZOOM_CURVES.length - 1, zoomAnimation));
		clearGlassLines = Math.max(0, Math.min(100, clearGlassLines));
		zoomDurationMs = Math.max(0, Math.min(1500, zoomDurationMs));
		zoomLevel = Float.isNaN(zoomLevel) ? 4f : Math.max(2f, Math.min(30f, zoomLevel));
		zoomScrollPercent = Math.max(ZOOM_SCROLL_MIN, Math.min(ZOOM_SCROLL_MAX, zoomScrollPercent));
		if (snaplookKey == null) {
			snaplookKey = "key.keyboard.unknown";
		}
		if (snaplookBackKey == null) {
			snaplookBackKey = "key.keyboard.unknown";
		}
		snaplookView = snaplookView == SNAPLOOK_BACK ? SNAPLOOK_BACK : 0;
		snaplookMode = snaplookMode == SNAPLOOK_TOGGLE ? SNAPLOOK_TOGGLE : 0;
		freelookMode = freelookMode == FREELOOK_TOGGLE ? FREELOOK_TOGGLE : 0;
		if ((blockOverlayColor & 0xFFFFFF) == 0 && (blockOverlayColor >>> 24) == 0) {
			blockOverlayColor = com.arcticlauncher.client.feature.BlockOverlay.DEFAULT_COLOR;
		}
		blockOverlayOpacity = com.arcticlauncher.client.feature.BlockOverlay.clampOpacity(blockOverlayOpacity);
		if (freelookKey == null) {
			freelookKey = "key.keyboard.left.alt";
		}
		if (crosshair == null) {
			crosshair = new CrosshairConfig();
		}
		if (waypointKey == null) {
			waypointKey = "key.keyboard.unknown";
		}
		if (lightKey == null) {
			lightKey = "key.keyboard.unknown";
		}
		lightRange = Math.max(4, Math.min(32, lightRange));
		lightStyle = Math.max(0, Math.min(2, lightStyle));
		if (stopwatchKey == null) {
			stopwatchKey = "key.keyboard.unknown";
		}
		if (musicPlayPauseKey == null) {
			musicPlayPauseKey = "key.keyboard.unknown";
		}
		if (musicNextKey == null) {
			musicNextKey = "key.keyboard.unknown";
		}
		if (musicPrevKey == null) {
			musicPrevKey = "key.keyboard.unknown";
		}
		if (autoGgMessage == null) {
			autoGgMessage = "gg";
		}
		if (countedItems == null) {
			countedItems = "totem_of_undying:Totems, ender_pearl:Pearls, golden_apple:Gapples";
		}
		if (chatMuted == null) {
			chatMuted = "";
		}
		if (chatHiddenWords == null) {
			chatHiddenWords = "";
		}
		if (soundRules == null) {
			soundRules = new java.util.ArrayList<SoundRule>();
		}
		if (autoReplies == null) {
			autoReplies = new java.util.ArrayList<AutoReply>();
		}
		if (quickMessages == null) {
			quickMessages = new java.util.ArrayList<QuickMessage>();
		}
		if (playerActions == null) {
			playerActions = com.arcticlauncher.client.feature.PlayerActions.defaults();
		}
		playerActions.removeIf(a -> a == null);
		for (PlayerAction a : playerActions) {
			a.label = a.label == null ? "" : a.label;
			a.command = a.command == null ? "" : a.command;
		}
		if (playerMenuKey == null) {
			playerMenuKey = "key.mouse.middle";
		}
		if (fullbrightKey == null) {
			fullbrightKey = "key.keyboard.unknown";
		}
		if (emoteKey == null) {
			emoteKey = "key.keyboard.b";
		}
		if (streamerKey == null) {
			streamerKey = "key.keyboard.unknown";
		}
		if (voiceKey == null) {
			voiceKey = "key.keyboard.v";
		}
		chatHistory = Math.max(100, Math.min(100_000, chatHistory));
		if (chatFilters == null) {
			chatFilters = new java.util.ArrayList<ChatFilter>();
		}
		if (chatFeedFilter == null) {
			chatFeedFilter = "";
		}
		if (hiresScreenshotKey == null) {
			hiresScreenshotKey = "key.keyboard.unknown";
		}
		hiresScreenshotResolution = com.arcticlauncher.client.feature.HiresScreenshot.Resolution.parse(hiresScreenshotResolution).id();
		if (replayKey == null) {
			replayKey = "key.keyboard.f9";
		}
		if (replayRecordKey == null) {
			replayRecordKey = "key.keyboard.f10";
		}
		if (clipSeconds <= 0) {
			clipSeconds = 30;
		}
		clipSeconds = Math.min(120, clipSeconds);
		replayVideoHeight = replayVideoHeight >= 1080 ? 1080 : 720;
		replayVideoFps = replayVideoFps >= 60 ? 60 : 30;
		if (proxy == null) {
			proxy = new ProxyConfig();
		}
		proxy.fillDefaults();
		if (controller == null) {
			controller = new com.arcticlauncher.client.controller.Controller.Settings();
		}
		controller.migrateDefaults();
		migrateTileSize();
		if (killSong == null) {
			killSong = "";
		}
		if (killEffect < 0) {
			killEffect = 0;
		}
		if (killEffectIntensity <= 0) {
			killEffectIntensity = 100;
		} else {
			killEffectIntensity = Math.max(50, Math.min(200, killEffectIntensity));
		}
		killSongVolume = Math.max(0, Math.min(100, killSongVolume));
		if (killSongSeconds < 0) {
			killSongSeconds = 8;
		}
		if (combatFeedback == null) {
			combatFeedback = hitMarker || hitSound > 0 || killSound > 0 || lowHealthWarning
					|| killEffect > 0 || !killSong.isEmpty();
		}
		if (titleBackgroundMode < TITLE_BG_PANORAMA || titleBackgroundMode > TITLE_BG_VANILLA) {
			titleBackgroundMode = TITLE_BG_PANORAMA;
		}
	}

	/**
	 * Save; returns an error message, or null. Written to a temporary file and moved over the old one, which
	 * stays as {@code arctic.json.bak}, so a crash or power loss mid-save never leaves a half-written file.
	 */
	public synchronized String save() {
		try {
			File dir = file.getParentFile();
			if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
				return "could not create " + dir;
			}
			recordExplicitChanges();
			byte[] bytes = GSON.toJson(this).getBytes(StandardCharsets.UTF_8);
			File tmp = new File(dir, file.getName() + ".tmp");
			try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
				out.write(bytes);
				out.getFD().sync();
			}
			if (file.isFile()) {
				Files.copy(file.toPath(), new File(dir, file.getName() + ".bak").toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
			try {
				Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
			return null;
		} catch (IOException e) {
			return e.toString();
		} catch (RuntimeException e) {
			// Gson walking a list another thread is changing: the caller saves again on the next change.
			return e.toString();
		}
	}
}
