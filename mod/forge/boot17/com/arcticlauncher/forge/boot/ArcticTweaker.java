package com.arcticlauncher.forge.boot;

import cpw.mods.fml.relauncher.CoreModManager;
import cpw.mods.fml.relauncher.FMLLaunchHandler;
import cpw.mods.fml.relauncher.FMLRelaunchLog;
import java.io.File;
import java.net.URL;
import java.util.List;
import net.minecraft.launchwrapper.ITweaker;
import net.minecraft.launchwrapper.Launch;
import net.minecraft.launchwrapper.LaunchClassLoader;

/**
 * Starts the Arctic Client on Forge 1.7.10, which has no Mixin of its own (the jar's manifest names this class as its
 * TweakClass; FML runs the tweakers once it has looked through the whole mods folder, so every other mod's jar is
 * already on the class path here).
 *
 * <p>Modpacks usually bring Mixin (UniMixins, GTNHMixins, MixinBooterLegacy...), and two copies of it on one class
 * path mix their classes and stop the game. So Arctic's jar has no loose Mixin class in it: if the pack has a Mixin,
 * that one is used, and only else the copy kept as a jar inside Arctic's is taken out and put on the class path.
 * MixinExtras is Arctic's own either way, in Arctic's package, in the build that fits that Mixin's ASM
 * ({@link MixinAsm}).
 *
 * <p>If any of it can't work (a Forge or a Mixin that is too old, a class path that can't be added to), Arctic stays off with a
 * line in the log and the game starts as if the jar weren't there: FML has already set the jar aside as a tweaker,
 * and it only becomes a mod again when all is well.
 *
 * <p>Mixin's classes are only reached by name: which jar they come from isn't known before this runs.
 */
public final class ArcticTweaker implements ITweaker {
	private static final String BOOTSTRAP = "org.spongepowered.asm.launch.MixinBootstrap";
	private static final String TWEAKER = "org.spongepowered.asm.launch.MixinTweaker";
	/** Set in LaunchWrapper's blackboard by whichever Mixin has been started. */
	private static final String STARTED = "mixin.initialised";
	/**
	 * The same mixins twice. In a modpack another mod may have changed the place a hook goes to: that feature is off
	 * then (the plugin logs it). With -Darctic.mixin.strict=true, for tests, a hook without its place is an error.
	 */
	private static final String CONFIG = Boolean.getBoolean("arctic.mixin.strict") ? "arctic-legacy.strict.mixins.json"
			: "arctic-legacy.mixins.json";
	/** 10.13.2.1300, the first Forge whose class transformers take Java 8 classes (the launcher's OLDEST_FORGE_1_7_10). */
	private static final int OLDEST_FORGE = 1300;
	private static final String JARS = "/META-INF/arctic/";

	private List<String> args;
	private File gameDir;
	private File assetsDir;
	private String profile;

	@Override
	public void acceptOptions(List<String> args, File gameDir, File assetsDir, String profile) {
		this.args = args;
		this.gameDir = gameDir;
		this.assetsDir = assetsDir;
		this.profile = profile;
	}

	@Override
	public void injectIntoClassLoader(LaunchClassLoader loader) {
		if (!FMLLaunchHandler.side().isClient()) {
			return;
		}
		try {
			String off = start(loader);
			if (off != null) {
				FMLRelaunchLog.warning("[Arctic] The Arctic Client is off: %s", off);
			}
		} catch (Throwable e) {
			FMLRelaunchLog.log(org.apache.logging.log4j.Level.ERROR, e, "[Arctic] The Arctic Client could not start and is off");
		}
	}

	/** Null when Arctic is on; else why it isn't. */
	private String start(LaunchClassLoader loader) throws Exception {
		// The copy of the class in the outer loader: the game's own is not loaded early for this.
		int forge = Class.forName("net.minecraftforge.common.ForgeVersion", true, Launch.class.getClassLoader()).getField("buildVersion").getInt(null);
		if (forge < OLDEST_FORGE) {
			return "Forge build " + forge + " can't read Java 8 classes, it needs 10.13.2." + OLDEST_FORGE + " or newer (10.13.4.1614 is best)";
		}
		NestedJars jars = new NestedJars(gameDir == null ? new File(".") : gameDir);
		boolean theirs = loader.getResource(BOOTSTRAP.replace('.', '/') + ".class") != null;
		if (!theirs) {
			URL mixin = jars.take(JARS + "mixin.jar", "mixin");
			if (!NestedJars.addToParent(loader, mixin)) {
				return "no Mixin in the mods folder, and this Java does not let mods add theirs (install UniMixins)";
			}
			NestedJars.add(loader, mixin);
			// For Forge17MixinPlugin.
			Launch.blackboard.put("arctic.mixin", Boolean.TRUE);
		}
		// Mixin lives in the loader LaunchWrapper came from, never in the game's: a second set of its classes there
		// would not fit the first. (LaunchWrapper leaves out a tweaker's package by itself; Mixin adds its others.)
		ClassLoader outer = Launch.class.getClassLoader();
		loader.addClassLoaderExclusion("org.spongepowered.asm.launch.");
		String version = (String) Class.forName(BOOTSTRAP, true, outer).getField("VERSION").get(null);
		if (!MixinAsm.supported(version)) {
			return "Mixin " + version + " from another mod is too old, it needs 0.8 or newer (replace that mod with UniMixins)";
		}
		String asm = MixinAsm.of(loader.getClassBytes("org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin"));
		if (asm == null) {
			return "Mixin " + version + " from another mod is a build Arctic doesn't know";
		}
		NestedJars.add(loader, jars.take(JARS + "mixinextras-" + asm + ".jar", "mixinextras-" + asm));

		// Another mod's Mixin that has not been started by now (its MixinTweaker is made before any tweaker runs)
		// is started here, as its own tweaker would.
		ITweaker mixin = null;
		if (Launch.blackboard.get(STARTED) == null) {
			mixin = (ITweaker) Class.forName(TWEAKER, true, outer).newInstance();
			mixin.acceptOptions(args, gameDir, assetsDir, profile);
		}
		// Now, not when the mixins are loaded: all copies of MixinExtras in a game work as one, which takes no more of them
		// once the first mixin of any mod is applied.
		Class.forName("com.arcticlauncher.shadow.mixinextras.MixinExtrasBootstrap", true, loader).getMethod("init").invoke(null);
		Class.forName("org.spongepowered.asm.mixin.Mixins", true, outer).getMethod("addConfiguration", String.class).invoke(null, CONFIG);
		if (mixin != null) {
			mixin.injectIntoClassLoader(loader);
		}
		loadAsMod();
		FMLRelaunchLog.info("[Arctic] Using Mixin %s %s", version, theirs ? "from another mod" : "from the Arctic Client");
		return null;
	}

	/** FML put this jar on its list of tweakers, which it doesn't look for mods in: take it off again. */
	private static void loadAsMod() throws Exception {
		String jar = new File(ArcticTweaker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getName();
		CoreModManager.getLoadedCoremods().remove(jar);
		CoreModManager.getReparseableCoremods().add(jar);
	}

	@Override
	public String getLaunchTarget() {
		return null;
	}

	@Override
	public String[] getLaunchArguments() {
		return new String[0];
	}
}
