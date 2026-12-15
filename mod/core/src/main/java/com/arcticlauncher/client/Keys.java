package com.arcticlauncher.client;

/**
 * Key codes the core understands (GLFW values). Adapters for LWJGL 2
 * versions translate before calling in.
 */
public final class Keys {
	public static final int ESCAPE = 256;
	public static final int ENTER = 257;
	public static final int TAB = 258;
	public static final int BACKSPACE = 259;
	public static final int A = 65;
	public static final int F = 70;
	public static final int V = 86;
	public static final int C = 67;
	public static final int DELETE = 261;
	public static final int HOME = 268;
	public static final int END = 269;
	public static final int X = 88;
	public static final int K = 75;
	public static final int P = 80;
	public static final int RIGHT = 262;
	public static final int LEFT = 263;
	public static final int DOWN = 264;
	public static final int UP = 265;
	/** Whatever key opens the Arctic menu (see {@link MenuKey}); adapters report it instead of the key's own code. */
	public static final int MENU = 1000;
	/** The search shortcut (see {@link SearchKey}) with its modifiers held; adapters report it instead of the key's own code. */
	public static final int SEARCH = 1001;

	public static final int MOUSE_LEFT = 0;
	public static final int MOUSE_RIGHT = 1;
	public static final int MOUSE_MIDDLE = 2;

	/** Minecraft's binding name for a core mouse button. */
	public static String mouseName(int button) {
		switch (button) {
			case MOUSE_LEFT:
				return "key.mouse.left";
			case MOUSE_RIGHT:
				return "key.mouse.right";
			case MOUSE_MIDDLE:
				return "key.mouse.middle";
			default:
				return "key.mouse." + (button + 1);
		}
	}

	private Keys() {}
}
