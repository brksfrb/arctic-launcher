package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.CapsLock.Context;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.MenuKey;
import com.arcticlauncher.client.feature.TitlePanorama;
import com.arcticlauncher.client.gfx.Backdrop;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Style;
import java.util.ArrayList;
import java.util.List;

/**
 * A full screen made of {@link Widget}s. Adapters show it inside a vanilla
 * screen and forward input; everything else happens here.
 */
public abstract class Page {
	private Widget[] widgetSnapshot;
	private final List<Widget> widgets = new ArrayList<Widget>();
	protected int width;
	protected int height;
	/** When the page was first drawn: it eases in for {@link #OPEN_SECONDS}. */
	private long openedAt;
	private long closingAt;
	private static final long CLOSE_NANOS = 125_000_000L;
	private static final float OPEN_SECONDS = 0.18f;
	/** It rises this far (GUI pixels) and grows from {@link #OPEN_SCALE} to full size. */
	private static final float OPEN_RISE = 8f;
	private static final float OPEN_SCALE = 0.97f;
	/**
	 * Moving between menu pages (a list to a feature, back, a category) keeps the
	 * shared frame and sidebar solid and only fades the new content in from
	 * {@link #HANDOFF_FLOOR}, so no frame shows the menu blank or see-through.
	 */
	private static final long HANDOFF_NANOS = 500_000_000L;
	private static final float HANDOFF_SECONDS = 0.14f;
	private static final float HANDOFF_FLOOR = 0.35f;
	/** When the last page went away (the next page opened within {@link #HANDOFF_NANOS} continues from it). */
	private static long handoffAt;
	/** This showing continues from another page: chrome solid, content eases in. */
	private boolean continued;
	private Widget pressed;
	/** The text box being typed in, if any. */
	private TextField focused;
	/** The game's text input is on for the page itself (see {@link #typesAnywhere}). */
	private boolean listening;

	/** Lay out for a screen size (also on resize). */
	public final void init(int width, int height) {
		this.width = width;
		this.height = height;
		// A text box the page adds again keeps the keyboard (live search).
		TextField keep = focused;
		focus(null);
		widgets.clear();
		widgetSnapshot = null;
		pressed = null;
		build();
		if (keep != null && widgets.contains(keep)) {
			focus(keep);
		}
		if (focused == null) {
			listen(typesAnywhere());
		}
	}

	/**
	 * Typing anywhere on the page goes to a text box (a search). Newer
	 * versions only send typed characters while something asked for text
	 * input, so such pages keep it on while nothing else has it.
	 */
	protected boolean typesAnywhere() {
		return false;
	}

	private void listen(boolean on) {
		if (listening != on) {
			listening = on;
			ArcticClient.platform().textInput(this, on);
		}
	}

	/** Move typing to {@code field} (null = nowhere). */
	protected final void focus(TextField field) {
		if (focused == field) {
			return;
		}
		if (focused != null) {
			focused.focused = false;
			focused.unselect();
			ArcticClient.platform().textInput(focused, false);
		}
		focused = field;
		if (field != null) {
			listen(false);
			field.focused = true;
			ArcticClient.platform().textInput(field, true);
		} else {
			listen(typesAnywhere());
		}
	}

	/** A typed character (Unicode code point). */
	public boolean charTyped(int codepoint) {
		if (focused == null) {
			return false;
		}
		focused.type(codepoint);
		return true;
	}

	/** The page is going away: stop typing. */
	public void removed() {
		focus(null);
		listen(false);
		if (closingAt == 0) handoffAt = System.nanoTime();
		if (arcticMenuChrome()) {
			// Shown again later (Back to the list kept open): eases in like a newly opened page.
			openedAt = 0L;
			closingAt = 0L;
			continued = false;
		}
	}

	/** Frame and sidebar drawn under everything, at full opacity when continuing from another page. */
	protected void drawChrome(Gfx g, Style s) {}

	/** Tab: the next text box on the page. */
	private void focusNext() {
		List<TextField> fields = new ArrayList<TextField>();
		for (Widget w : widgets) {
			if (w instanceof TextField && w.enabled && w.visible) {
				fields.add((TextField) w);
			}
		}
		if (!fields.isEmpty()) {
			int at = fields.indexOf(focused);
			focus(fields.get((at + 1) % fields.size()));
		}
	}

	protected abstract void build();

	protected final void rebuild() {
		init(width, height);
	}

	protected final <T extends Widget> T add(T widget) {
		widgets.add(widget);
		widgetSnapshot = null;
		return widget;
	}

	protected static Style style() {
		return ArcticClient.style();
	}

	/** Draw the Arctic backdrop; otherwise the game shows behind (blurred). */
	public boolean ownBackground() {
		return !ArcticClient.platform().inWorld();
	}

	/** Without {@link #ownBackground()}: blur and dim the game behind. */
	public boolean dimWorld() {
		return true;
	}

	public boolean pausesGame() {
		return true;
	}

	/** Where Escape goes instead of closing (an inner page's outer one), or null. */
	protected Page escapeTo() {
		return null;
	}

	public boolean closeOnEscape() {
		return true;
	}

	protected boolean arcticMenuChrome() { return false; }

	public final boolean arcticMenu() { return arcticMenuChrome() && style().isArctic(); }

	public void render(Gfx g, int mx, int my) {
		boolean themed = arcticMenu();
		boolean previousEdges = Draw.fancy;
		Draw.fancy = ArcticClient.config().fancy || themed && Draw.TEST_MENU_FANCY;
		boolean previousText = g.menuText(themed && Draw.TEST_MENU_FANCY);
		try {
			renderPage(g, mx, my, themed ? ArcticClient.buttonStyle() : style(), themed);
		} finally {
			g.menuText(previousText);
			Draw.fancy = previousEdges;
		}
	}

	private void renderPage(Gfx g, int mx, int my, Style s, boolean themed) {
		Hints.frame(mx, my);
		if (ownBackground()) {
			if (themed && TitlePanorama.showBehindMenus() && ArcticClient.platform().hasMenuPanorama()) {
				Backdrop.veil(g, s);
			} else {
				Backdrop.render(g, s);
			}
		} else if (themed && dimWorld()) {
			Backdrop.worldVeil(g, s);
		}
		float open = openProgress();
		float closed = closingAt == 0 ? 0f : Math.min(1f, (System.nanoTime() - closingAt) / (float) CLOSE_NANOS);
		float easedOpen = 1f - (1f - open) * (1f - open) * (1f - open);
		float closing = 1f - closed * closed;
		boolean fades = (themed || continued) && animatesIn();
		float content = continued ? HANDOFF_FLOOR + (1f - HANDOFF_FLOOR) * easedOpen : easedOpen;
		float chromeOpacity = continued ? closing : easedOpen * closing;
		float previousOpacity = 1f;
		if (fades) previousOpacity = g.opacity(chromeOpacity);
		boolean opening = !themed && !continued && open < 1f;
		if (opening) {
			// Ease out: quick at first, settling into place.
			float e = easedOpen;
			float cx = width / 2f;
			float cy = height / 2f;
			g.push();
			g.translate(cx, cy + (1f - e) * OPEN_RISE);
			g.scale(OPEN_SCALE + (1f - OPEN_SCALE) * e);
			g.translate(-cx, -cy);
		}
		drawChrome(g, s);
		if (fades) g.opacity(content * closing);
		drawBehind(g, s, mx, my);
		for (Widget w : snapshot()) {
			if (!w.visible || !w.onScreen()) {
				continue;
			}
			float before = fades && w.chrome ? g.opacity(chromeOpacity) : -1f;
			if (w.clip != null) {
				g.scissor(w.clip[0], w.clip[1], w.clip[2], w.clip[3]);
				w.render(g, s, mx, my);
				g.endScissor();
			} else {
				w.render(g, s, mx, my);
			}
			if (before >= 0f) g.opacity(before);
		}
		drawAbove(g, s, mx, my);
		if (opening) {
			g.pop();
		}
		if (fades) g.opacity(previousOpacity);
		boolean menuText = g.menuText(false);
		com.arcticlauncher.client.notice.Notices.render(g, s);
		g.menuText(menuText);
		Hints.draw(g, s, width, height);
	}

	/** Whether the page eases in when opened (not where things must stay put, like the HUD). */
	protected boolean animatesIn() {
		return true;
	}

	/** 0 when first drawn, 1 once the opening animation is done. */
	private float openProgress() {
		if (!animatesIn()) {
			return 1f;
		}
		long now = System.nanoTime();
		if (openedAt == 0L) {
			openedAt = now;
			continued = arcticMenuChrome() && handoffAt != 0L && now - handoffAt < HANDOFF_NANOS;
		}
		return Math.min(1f, (now - openedAt) / 1e9f / (continued ? HANDOFF_SECONDS : OPEN_SECONDS));
	}

	protected void drawBehind(Gfx g, Style s, int mx, int my) {}

	protected void drawAbove(Gfx g, Style s, int mx, int my) {}

	private Widget[] snapshot() {
		if (widgetSnapshot == null) widgetSnapshot = widgets.toArray(new Widget[widgets.size()]);
		return widgetSnapshot;
	}

	public boolean mouseClicked(double mx, double my, int button) {
		if (closingAt != 0) return true;
		Widget[] all = snapshot();
		for (int i = all.length - 1; i >= 0; i--) {
			Widget w = all[i];
			if (w.enabled && w.visible && w.contains(mx, my)) {
				pressed = w;
				focus(w instanceof TextField ? (TextField) w : null);
				return w.click(mx, my, button);
			}
		}
		focus(null);
		return false;
	}

	public boolean mouseReleased(double mx, double my, int button) {
		Widget w = pressed;
		pressed = null;
		if (w == null) {
			return false;
		}
		w.release(mx, my, button);
		return true;
	}

	public boolean mouseDragged(double mx, double my, int button) {
		return pressed != null && pressed.drag(mx, my, button);
	}

	public boolean mouseScrolled(double mx, double my, double amount) {
		return false;
	}

	/**
	 * A key press: {@code key} in core codes ({@link Keys}), {@code nativeKey}
	 * as the game reported it (for binding keys, see {@code Platform.keyName}).
	 */
	public boolean keyPressed(int key, int nativeKey) {
		if (closingAt != 0) return true;
		if (focused != null) {
			if (key == Keys.ENTER && focused.submit()) {
				return true;
			}
			if (key == Keys.ESCAPE || key == Keys.ENTER) {
				focus(null);
				return true;
			}
			if (key == Keys.TAB) {
				focusNext();
				return true;
			}
			// While a field has the keyboard the menu key is not a shortcut: a typing key (a rebound
			// "M") types, and one that doesn't (Right Shift) is ignored. Escape still leaves the field
			// and then closes the page, so the menu can always be closed.
			if (key == Keys.MENU) {
				return !MenuKey.types(MenuKey.current()) || focused.keyPressed(key);
			}
			return focused.keyPressed(key);
		}
		if (key == Keys.TAB) {
			focusNext();
			return true;
		}
		if (key == Keys.ESCAPE) {
			Page outer = escapeTo();
			if (outer != null) {
				ArcticClient.platform().openPage(outer);
				return true;
			}
			if (closeOnEscape()) {
				close();
				return true;
			}
		}
		if (key == Keys.MENU) {
			return menuKey();
		}
		return false;
	}

	/** A text field has the keyboard (don't rebuild under the player's typing). */
	protected boolean typing() {
		return focused != null;
	}

	public final boolean hasKeyButtons() {
		for (Widget widget : widgets) {
			if (widget instanceof KeyButton) {
				return true;
			}
		}
		return false;
	}

	public final Context capsLockContext() {
		for (Widget widget : widgets) {
			if (widget instanceof KeyButton && ((KeyButton) widget).listening()) {
				return Context.REBIND;
			}
		}
		return typing() ? Context.TEXT : Context.SHORTCUTS;
	}

	/** The menu key: opens the Arctic menu over this page. */
	protected boolean menuKey() {
		ArcticClient.platform().openPageOver(ArcticClient.arcticMenu());
		return true;
	}

	/** The adapter closes after the final fade frame instead of changing screens during extraction. */
	public final boolean finishedClosing() {
		return closingAt != 0 && System.nanoTime() - closingAt >= CLOSE_NANOS;
	}

	public void close() {
		if (closingAt != 0) return;
		if (arcticMenu() && animatesIn() && openedAt != 0) {
			closingAt = System.nanoTime();
			focus(null);
		} else {
			ArcticClient.platform().closePage();
		}
	}

	/** Called 20 times a second while shown. */
	public void tick() {}
}
