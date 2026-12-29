package com.arcticlauncher.client.config;

/** A custom crosshair (drawn instead of Minecraft's when enabled). */
public final class CrosshairConfig {
	public static final String[] STYLES = {"cross", "dot", "circle", "cross-dot", "custom", "image"};
	/** The picture for the "image" style, in the game's config folder. */
	public static final String IMAGE_FILE = "arctic-crosshair.png";
	public static final int[] COLORS = {0xFFFFFFFF, 0xFF7DD3FC, 0xFF86EFAC, 0xFFFDE047, 0xFFF87171, 0xFFE879F9, 0xFF000000};
	/** Side length of the freehand pixel drawing grid (odd so center is exact pixel (7, 7)). */
	public static final int GRID = 15;
	public static final int SLOT_COUNT = 3;

	public boolean enabled;
	/** Adapt the custom or vanilla crosshair to the current hit and held item. */
	public boolean dynamic;
	/** Dynamic: hide the crosshair when aiming at air or nothing in reach. */
	public boolean dynamicHideAir = true;
	/** Dynamic: the check / X for tool effectiveness on blocks. */
	public boolean dynamicToolIndicator = true;
	/** Dynamic: corner brackets on mobs and players. */
	public boolean dynamicEntityBrackets = true;
	/** Dynamic: the closing-arms style while holding a bow, crossbow or trident. */
	public boolean dynamicRanged = true;
	public String style = "cross";
	/** Arm length in GUI pixels. */
	public int size = 5;
	/** Empty space in the middle. */
	public int gap = 2;
	public int thickness = 1;
	public int color = 0xFFFFFFFF;
	/** A dark outline so it shows on bright blocks. */
	public boolean outline = true;
	/** A different colour when aiming at a player, hostile or passive mob. */
	public boolean targetColors;
	public int playerColor = 0xFFF87171;
	public int hostileColor = 0xFFFB923C;
	public int passiveColor = 0xFF86EFAC;
	/** Freehand 15x15 pixel grid ("1" = lit, "0" = empty, row-major, 225 chars). */
	public String customGrid = "";
	/** Active saved preset slot (0..2). */
	public int activeSlot;
	/** Saved preset slots for quick switching (e.g. 1.8 PvP, 1.9+, custom). */
	public Slot[] slots;

	public static final class Slot {
		public String style = "cross";
		public int size = 5;
		public int gap = 2;
		public int thickness = 1;
		public int color = 0xFFFFFFFF;
		public boolean outline = true;
		public boolean targetColors;
		public String customGrid = "";
	}

	public void ensureSlots() {
		if (activeSlot < 0 || activeSlot >= SLOT_COUNT) {
			activeSlot = 0;
		}
		if (slots == null || slots.length != SLOT_COUNT) {
			Slot[] next = new Slot[SLOT_COUNT];
			for (int i = 0; i < SLOT_COUNT; i++) {
				next[i] = (slots != null && i < slots.length && slots[i] != null) ? slots[i] : defaultSlot(i);
			}
			slots = next;
			saveToSlot(slots[activeSlot]);
		} else {
			for (int i = 0; i < SLOT_COUNT; i++) {
				if (slots[i] == null) {
					slots[i] = defaultSlot(i);
				}
			}
		}
	}

	private static Slot defaultSlot(int index) {
		Slot s = new Slot();
		if (index == 1) {
			s.style = "dot";
			s.size = 2;
			s.gap = 0;
			s.thickness = 2;
			s.color = 0xFF7DD3FC;
		} else if (index == 2) {
			s.style = "custom";
			s.customGrid = defaultGrid();
		}
		return s;
	}

	public void selectSlot(int index) {
		if (index < 0 || index >= SLOT_COUNT) return;
		ensureSlots();
		if (index == activeSlot) return;
		saveToSlot(slots[activeSlot]);
		activeSlot = index;
		loadFromSlot(slots[activeSlot]);
	}

	public void saveActiveSlot() {
		ensureSlots();
		saveToSlot(slots[activeSlot]);
	}

	private void saveToSlot(Slot s) {
		s.style = style == null ? "cross" : style;
		s.size = size;
		s.gap = gap;
		s.thickness = thickness;
		s.color = color;
		s.outline = outline;
		s.targetColors = targetColors;
		s.customGrid = customGrid == null ? "" : customGrid;
	}

	private void loadFromSlot(Slot s) {
		style = s.style == null ? "cross" : s.style;
		size = s.size;
		gap = s.gap;
		thickness = s.thickness;
		color = s.color;
		outline = s.outline;
		targetColors = s.targetColors;
		customGrid = s.customGrid == null ? "" : s.customGrid;
	}

	public static String defaultGrid() {
		char[] bits = new char[GRID * GRID];
		java.util.Arrays.fill(bits, '0');
		int mid = GRID / 2;
		for (int d = 2; d <= 5; d++) {
			bits[mid * GRID + (mid - d)] = '1';
			bits[mid * GRID + (mid + d)] = '1';
			bits[(mid - d) * GRID + mid] = '1';
			bits[(mid + d) * GRID + mid] = '1';
		}
		bits[mid * GRID + mid] = '1';
		return new String(bits);
	}

	public String gridData() {
		if (customGrid == null || customGrid.length() != GRID * GRID) {
			customGrid = defaultGrid();
		}
		return customGrid;
	}

	public boolean gridPixel(int x, int y) {
		if (x < 0 || y < 0 || x >= GRID || y >= GRID) return false;
		return gridData().charAt(y * GRID + x) == '1';
	}

	public void setGridPixel(int x, int y, boolean on) {
		if (x < 0 || y < 0 || x >= GRID || y >= GRID) return;
		char[] bits = gridData().toCharArray();
		bits[y * GRID + x] = on ? '1' : '0';
		customGrid = new String(bits);
		saveActiveSlot();
	}

	public void clearGrid() {
		char[] bits = new char[GRID * GRID];
		java.util.Arrays.fill(bits, '0');
		customGrid = new String(bits);
		saveActiveSlot();
	}
}
