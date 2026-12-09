package net.minecraft.fake;

import java.util.Collections;
import java.util.Map;

/** Like the 1.19.3+ VanillaPackResourcesBuilder: finds the jar by .mcassetsroot, makes the pack. */
public class NewVanillaPackBuilder {
	private static final String ROOT = ".mcassetsroot";

	public NewVanillaPack build(Map<String, String> files) {
		return new NewVanillaPack(Collections.singletonList(ROOT), files);
	}
}
