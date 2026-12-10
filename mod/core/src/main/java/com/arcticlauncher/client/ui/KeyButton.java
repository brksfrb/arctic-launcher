package com.arcticlauncher.client.ui;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;

import com.arcticlauncher.client.Lang;
/**
 * Shows a key binding; click it, then press a key or a mouse button to
 * change it (Escape clears it, like Minecraft's controls). The page
 * forwards the next key press.
 */
public class KeyButton extends Widget {
	/** Reads and writes the binding (a Minecraft key name). */
	public interface Binding {
		String get();

		void set(String key);

		/** True for a combo binding (modifiers + key, see {@code SearchKey}): Esc cancels, Backspace resets it. */
		default boolean combo() {
			return false;
		}

		/** What a combo binding resets to. */
		default String reset() {
			return UNBOUND;
		}
	}

	public static final String UNBOUND = "key.keyboard.unknown";

	private final Binding binding;
	private final boolean keyboardOnly;
	private boolean listening;
	/** Shown before the key ("Push to talk: V"), or null. */
	private String prefix;

	public KeyButton(Binding binding) {
		this(binding, false);
	}

	public KeyButton(Binding binding, boolean keyboardOnly) {
		this.binding = binding;
		this.keyboardOnly = keyboardOnly;
	}

	/** Say what the key does on the button itself. */
	public KeyButton prefix(String text) {
		prefix = text;
		return this;
	}

	public boolean listening() {
		return listening;
	}

	@Override
	protected void draw(Gfx g, Style s, int mx, int my, float dt) {
		if (listening) {
			Skin.primary(g, s, x, y, w, h, true, 1f);
			Draw.centered(g, Draw.fitCentered(g, Lang.t(binding.combo() ? "mods.press_a_combo_esc_cancels" : "mods.press_a_key_esc_none"), w - 6, x + w / 2, y + (h - 8) / 2), x + w / 2, y + (h - 8) / 2,
					s.onAccent, false);
			return;
		}
		Skin.button(g, s, x, y, w, h, enabled, hover);
		String key = binding.get();
		if (binding.combo()) {
			Draw.centered(g, Draw.fitCentered(g, com.arcticlauncher.client.SearchKey.label(key), w - 6, x + w / 2, y + (h - 8) / 2), x + w / 2,
					y + (h - 8) / 2, s.text, true);
			return;
		}
		String label = key == null || UNBOUND.equals(key) ? "None" : ArcticClient.platform().keyLabel(key);
		if (prefix != null) {
			label = prefix + label;
		}
		Draw.centered(g, Draw.fitCentered(g, label, w - 6, x + w / 2, y + (h - 8) / 2), x + w / 2, y + (h - 8) / 2, s.text, true);
	}

	/**
	 * Left click starts listening (and, while listening, cancels). While
	 * listening, other mouse buttons cancel combos or set bindings that allow mouse input.
	 */
	@Override
	public boolean click(double mx, double my, int button) {
		if (!enabled) {
			return false;
		}
		if (listening && button != Keys.MOUSE_LEFT && binding.combo()) {
			listening = false;
			return true;
		}
		if (listening && !keyboardOnly && button != Keys.MOUSE_LEFT) {
			listening = false;
			binding.set(mouseName(button));
			ArcticClient.saveConfig();
			return true;
		}
		if (button != Keys.MOUSE_LEFT) {
			return false;
		}
		listening = !listening;
		return true;
	}

	/** Minecraft's name for a mouse button (0 left, 1 right, 2 middle, then 4, 5…). */
	static String mouseName(int button) {
		switch (button) {
			case 0:
				return "key.mouse.left";
			case 1:
				return "key.mouse.right";
			case 2:
				return "key.mouse.middle";
			default:
				return "key.mouse." + (button + 1);
		}
	}

	/** Take a key press while listening; true if used. Escape (or Backspace) clears it, like Minecraft's controls. */
	public boolean keyPressed(int key, int nativeKey) {
		if (!listening) {
			return false;
		}
		if (binding.combo()) {
			String name = ArcticClient.platform().keyName(nativeKey);
			if (com.arcticlauncher.client.SearchKey.isModifier(name)) {
				return true; // still choosing the modifiers: wait for the key itself
			}
			listening = false;
			if (key == Keys.ESCAPE) {
				return true; // cancel, keep the old combo
			}
			String combo = key == Keys.BACKSPACE ? binding.reset() : com.arcticlauncher.client.SearchKey.fromHeld(name);
			if (com.arcticlauncher.client.SearchKey.allowed(combo)) {
				binding.set(combo);
				ArcticClient.saveConfig();
			}
			return true;
		}
		listening = false;
		if (key == Keys.ESCAPE || key == Keys.BACKSPACE) {
			binding.set(UNBOUND);
		} else {
			binding.set(ArcticClient.platform().keyName(nativeKey));
		}
		ArcticClient.saveConfig();
		return true;
	}
}
