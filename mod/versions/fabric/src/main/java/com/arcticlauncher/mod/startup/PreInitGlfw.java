package com.arcticlauncher.mod.startup;

import java.util.function.Consumer;

/**
 * Clears GLFW errors a mod left pending before the game started GLFW. Vanilla's first step in starting
 * it is to throw on any pending error, so one stray pre-init call (a mod asking for a key's name, say)
 * ended in "GLFW error before init: [0x10001]The GLFW library is not initialized" and the game exiting
 * (crash #1050).
 */
public final class PreInitGlfw {
	/** More than any real run of stale errors; a stuck source can't hold the game here. */
	static final int MAX_DRAIN = 16;

	private PreInitGlfw() {
	}

	/** GLFW's error state: takes the oldest pending error and returns its code (0 for none). */
	public interface Errors {
		int next();

		/** The text of the error {@link #next} just returned, or null. */
		String description();
	}

	/** Takes every pending error (at most {@link #MAX_DRAIN}), warns about each, and returns how many there were. */
	public static int drain(Errors errors, Consumer<String> warn) {
		int drained = 0;
		try {
			while (drained < MAX_DRAIN) {
				int code = errors.next();
				if (code == 0) {
					break;
				}
				drained++;
				String text = errors.description();
				warn.accept("Cleared GLFW error left by a mod before startup: [0x" + Integer.toHexString(code) + "]" // i18n-ignore: log line
						+ (text == null ? "" : text));
			}
		} catch (Throwable unavailable) {
			// GLFW can't be asked: leave it to the game, as without this.
		}
		return drained;
	}

	//#if MC < 26.3
	/** The real GLFW, which can be asked before it is initialized. */
	public static int drainGlfw(Consumer<String> warn) {
		return drain(new Errors() {
			private String description;

			@Override
			public int next() {
				try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
					org.lwjgl.PointerBuffer text = stack.mallocPointer(1);
					int code = org.lwjgl.glfw.GLFW.glfwGetError(text);
					description = code == 0 || text.get(0) == 0 ? null : org.lwjgl.system.MemoryUtil.memUTF8(text.get(0));
					return code;
				}
			}

			@Override
			public String description() {
				return description;
			}
		}, warn);
	}
	//#endif
}
