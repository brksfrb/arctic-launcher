package com.arcticlauncher.forge.boot;

import java.nio.charset.StandardCharsets;

/**
 * Which ASM a Mixin build was made with. The builds for 1.7.10 carry their own under one of two package names (Forge's
 * is too old for them), the others use the game's; MixinExtras hands ASM's classes to Mixin and back, so it has to be
 * built for the same one. Arctic has all three (mod/forge/build_forge.py).
 */
final class MixinAsm {
	private static final String[][] KNOWN = {
			// UniMixins (and Mixin before 0.8.3)
			{"lib", "org/spongepowered/asm/lib/tree/ClassNode"},
			// GTNHMixins, MixinBooterLegacy
			{"libraries", "org/spongepowered/libraries/org/objectweb/asm/tree/ClassNode"},
			// The rest: ASM as it is
			{"asm", "org/objectweb/asm/tree/ClassNode"},
	};

	private MixinAsm() {
	}

	/** The name of the MixinExtras build for the Mixin whose IMixinConfigPlugin class this is; null for one not known. */
	static String of(byte[] plugin) {
		if (plugin == null) {
			return null;
		}
		String text = new String(plugin, StandardCharsets.ISO_8859_1);
		for (String[] known : KNOWN) {
			// With the descriptor's L in front: "org/objectweb/asm/..." alone is also the end of the relocated names.
			if (text.contains("L" + known[1] + ";")) {
				return known[0];
			}
		}
		return null;
	}

	/** Whether Mixin {@code version} ("0.8.7", "0.7.11-SNAPSHOT") is 0.8 or newer. */
	static boolean supported(String version) {
		String[] parts = version.split("[^0-9]+");
		try {
			int major = Integer.parseInt(parts[0]);
			return major > 0 || parts.length > 1 && Integer.parseInt(parts[1]) >= 8;
		} catch (NumberFormatException e) {
			return false;
		}
	}
}
