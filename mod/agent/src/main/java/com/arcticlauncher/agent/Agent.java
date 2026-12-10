package com.arcticlauncher.agent;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * ArcticAgent for games without the Arctic Client: Arctic skins, plain capes and the Arctic icon
 * next to Arctic players' names, on Vanilla, Fabric, Forge, NeoForge and Quilt.
 *
 * <p>Started with {@code -javaagent:arctic-agent.jar[=options]} by the launcher. Options, comma
 * separated: {@code looks=off} (the launcher setting is off), {@code server=<url>} (the Arctic
 * server), {@code self=<uuid>} and {@code name=<name>} (the account the game is started with, so
 * that offline-mode servers, which give it another UUID, still show its Arctic look). Only texture
 * lookups and how names are drawn change: login, joining servers, chat
 * signing and profile keys are never touched.
 */
public final class Agent {
	/** Off once something that does its own skins turns up while the game runs (see {@link Transformer}). */
	private static volatile String stopped;

	private Agent() {}

	public static void premain(String args, Instrumentation instrumentation) {
		try {
			start(args, instrumentation);
		} catch (Throwable t) {
			Log.info("not started: " + t);
		}
	}

	static void start(String args, Instrumentation instrumentation) {
		Options options = Options.parse(args);
		if (!options.looks) {
			Log.info("Arctic skins, capes and badge disabled (launcher setting)");
			return;
		}
		String skip = Skip.reason(modFiles(new File(System.getProperty("user.dir", "."))), jvmArguments(),
				System.getProperties(), ClassLoader.getSystemClassLoader());
		if (skip != null) {
			Log.info("Arctic skins, capes and badge off: " + skip);
			return;
		}
		Looks looks = new Looks(new Looks.HttpSource(options.server), Looks.SYSTEM_CLOCK);
		LocalTextures local = LocalTextures.needed() ? LocalTextures.start(options.server, looks) : null;
		Hooks hooks = new Hooks(looks, options.server, local, options.self, options.name);
		Hooks.install(hooks);
		Presence.start(new Presence(hooks, new File(System.getProperty("user.dir", "."), "config"), options.server,
				Presence.http(options.server), Looks.SYSTEM_CLOCK), options.self != null);
		instrumentation.addTransformer(new Transformer(), false);
		Log.info("Arctic skins, capes and badge on (" + options.server + ")");
	}

	/** Whether the hooks still do anything. */
	static boolean active() {
		return stopped == null;
	}

	/** Something that changes skins itself showed up: from now on every hook gives back what it was given. */
	static void stop(String reason) {
		if (stopped == null) {
			stopped = reason;
			Log.info("Arctic skins, capes and badge off: " + reason);
		}
	}

	/** Tests only: active again. */
	static void reset() {
		stopped = null;
		Hooks.oldFontHooked = false;
		Hooks.flatFontHooked = false;
		Hooks.packHooked = false;
	}

	/** Jar names in {@code mods/} and one folder deeper (Forge's {@code mods/1.8.9/}), lower case. */
	static List<String> modFiles(File gameDir) {
		File mods = new File(gameDir, "mods");
		File[] top = mods.listFiles();
		if (top == null) {
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<String>();
		for (File f : top) {
			if (f.isDirectory()) {
				File[] inner = f.listFiles();
				if (inner != null) {
					for (File g : inner) {
						add(out, g);
					}
				}
			} else {
				add(out, f);
			}
		}
		return out;
	}

	private static void add(List<String> out, File f) {
		String name = f.getName().toLowerCase(java.util.Locale.ROOT);
		if (f.isFile() && (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".litemod"))) {
			out.add(name);
		}
	}

	/** The JVM's own options (never the game's arguments, which hold the access token). */
	private static List<String> jvmArguments() {
		try {
			return ManagementFactory.getRuntimeMXBean().getInputArguments();
		} catch (Throwable t) {
			return Collections.emptyList();
		}
	}

	/** {@code -javaagent:…=options}. */
	static final class Options {
		static final String DEFAULT_SERVER = "https://cosmetics.arcticlauncher.com";

		final boolean looks;
		final String server;
		/** The launcher's account: its UUID and name (null when not told or malformed). */
		final java.util.UUID self;
		final String name;

		Options(boolean looks, String server, java.util.UUID self, String name) {
			this.looks = looks;
			this.server = server;
			this.self = self != null && name != null ? self : null;
			this.name = self != null && name != null ? name : null;
		}

		static Options parse(String args) {
			boolean looks = true;
			String server = DEFAULT_SERVER;
			java.util.UUID self = null;
			String name = null;
			if (args != null) {
				for (String part : args.split(",")) {
					int eq = part.indexOf('=');
					String key = (eq < 0 ? part : part.substring(0, eq)).trim();
					String value = eq < 0 ? "" : part.substring(eq + 1).trim();
					if (key.equals("looks")) {
						looks = !value.equals("off");
					} else if (key.equals("server") && (value.startsWith("https://") || value.startsWith("http://"))) {
						server = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
					} else if (key.equals("self")) {
						self = Looks.uuid(value);
					} else if (key.equals("name") && value.matches("[A-Za-z0-9_]{1,16}")) {
						name = value;
					}
				}
			}
			return new Options(looks, server, self, name);
		}
	}

	/** Why the agent leaves skins alone in this game, or null. */
	static final class Skip {
		/** Jar name parts of mods that do their own skins or capes. */
		private static final String[][] MODS = {
				{"arctic-mod", "the Arctic Client is installed"},
				{"arcticclient", "the Arctic Client is installed"},
				{"arctic-client", "the Arctic Client is installed"},
				{"polarium", "Polarium is installed"},
				{"customskinloader", "CustomSkinLoader is installed"},
				{"skinsrestorer", "SkinsRestorer is installed"},
				{"elyby", "the Ely.by skin system is installed"},
				{"ely.by", "the Ely.by skin system is installed"},
				{"ely-by", "the Ely.by skin system is installed"},
				{"skinsystem", "the Ely.by skin system is installed"},
				{"moreskin", "MoreSkin is installed"},
				{"skinswapper", "a skin swapper mod is installed"},
				{"skin-swapper", "a skin swapper mod is installed"},
				{"skin_swapper", "a skin swapper mod is installed"},
				{"fabrictailor", "FabricTailor is installed"},
				{"fabric-tailor", "FabricTailor is installed"},
				{"skinshuffle", "SkinShuffle is installed"},
				{"offlineskins", "OfflineSkins is installed"},
				{"tlskincape", "TLSkinCape is installed"},
				{"essential", "Essential is installed (its own skins and capes)"},
				{"minecraftcapes", "MinecraftCapes is installed"},
				// The Fabric "Capes" mod: capes-<version>.jar
				{"capes-", "a cape mod is installed"},
				{"cosmetica", "Cosmetica is installed"},
				{"labymod", "LabyMod is installed"},
		};

		/** Classes of the same, noticed while the game loads them (a jar can have any name). */
		static final String[][] PACKAGES = {
				{"com/arcticlauncher/client/", "the Arctic Client is loaded"},
				{"com/arcticlauncher/mod/", "the Arctic Client is loaded"},
				{"com/arcticlauncher/polarium/", "Polarium is loaded"},
				{"customskinloader/", "CustomSkinLoader is loaded"},
				{"net/skinsrestorer/", "SkinsRestorer is loaded"},
				{"by/ely/", "the Ely.by skin system is loaded"},
				{"moe/yushi/authlibinjector/", "authlib-injector is loaded"},
				{"org/samo_lego/fabrictailor/", "FabricTailor is loaded"},
				{"dev/imb11/skinshuffle/", "SkinShuffle is loaded"},
				{"lain/mods/skins/", "OfflineSkins is loaded"},
				{"org/tlauncher/", "TLSkinCape is loaded"},
				{"gg/essential/", "Essential is loaded (its own skins and capes)"},
				{"net/minecraftcapes/", "MinecraftCapes is loaded"},
				{"me/cael/capes/", "the Capes mod is loaded"},
				{"cc/cosmetica/", "Cosmetica is loaded"},
				{"net/labymod/", "LabyMod is loaded"},
		};

		private Skip() {}

		static String reason(List<String> modFiles, List<String> jvmArgs, Properties props, ClassLoader system) {
			for (String file : modFiles) {
				for (String[] mod : MODS) {
					if (file.contains(mod[0])) {
						return mod[1] + " (" + file + ")";
					}
				}
			}
			for (String arg : jvmArgs) {
				String lower = arg.toLowerCase(java.util.Locale.ROOT);
				if (lower.startsWith("-javaagent:") && (lower.contains("authlib-injector") || lower.contains("authlibinjector"))) {
					return "authlib-injector is attached";
				}
			}
			for (Map.Entry<Object, Object> e : props.entrySet()) {
				if (e.getKey() instanceof String && ((String) e.getKey()).startsWith("authlibinjector.")) {
					return "authlib-injector is attached";
				}
			}
			if (system != null && (system.getResource("com/arcticlauncher/client/ArcticClient.class") != null
					|| system.getResource("moe/yushi/authlibinjector/Premain.class") != null)) {
				return "the Arctic Client or authlib-injector is on the class path";
			}
			return null;
		}

		/** The reason a class with this internal name stops the agent, or null. */
		static String forClass(String internalName) {
			for (String[] p : PACKAGES) {
				if (internalName.startsWith(p[0])) {
					return p[1];
				}
			}
			return null;
		}
	}
}
