package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.config.ClientConfig;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;

/**
 * {@code -Darctic.selftest=chattranslate}: the chat translator in a real game, shared by the Fabric and
 * legacy adapters. Messages go into the chat, the chat opens, the cursor is put on a message and the
 * button must show at the end of its last line; a click must put the translation in (the sender kept),
 * another the original back, and the "line under it" mode must show both. The translator is a stand-in
 * unless {@code -Darctic.translate.real=true}, which also sends one real request.
 */
public final class ChatTranslateProof {
	public static final String SENDER_BODY = "hola amigos, ¿cómo estáis?";
	public static final String SENDER = "<Steve> " + SENDER_BODY;
	public static final String WRAP = "§7[§6VIP§7] §eAlex§7: §festa es una frase bastante larga que ocupa más de una línea en el chat"
			+ " para comprobar dónde aparece el botón de traducir";
	public static final String WRAP_PLAIN = ChatTranslate.strip(WRAP);
	public static final String GERMAN = "<Alex> Guten Morgen zusammen, wie geht es euch heute?";
	public static final String LAST = "ok";

	/** What the version adapter does for the proof. */
	public interface Game {
		/** Put "<Steve> " (name in aqua, as its own styled part) + body into the chat. */
		void addSender(String name, String body);
		void add(String text);
		void openChat();
		ChatTranslate.Hover hover(int x, int y);
		/** Move the real cursor to a GUI pixel. */
		void cursor(int x, int y);
		int width();
		int height();
		/** Every wrapped chat line's text, newest first. */
		java.util.List<String> lines();
		void shot(String name);
		void later(int seconds, Runnable step);
		void openSettings();
		void finish(boolean ok);
	}

	private static PrintWriter log;
	private static int failed;
	private static String version;

	private ChatTranslateProof() {}

	public static void start(final Game game, String versionName) {
		version = versionName;
		try {
			File dir = new File(System.getProperty("arctic.translate.proof", "/home/claude/chattranslate-proof"));
			dir.mkdirs();
			log = new PrintWriter(new FileWriter(new File(dir, version + "-log.txt")), true);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		ClientConfig c = ArcticClient.config();
		c.chatTranslate = true;
		c.chatTranslateMode = ChatTranslate.MODE_REPLACE;
		c.chatTranslateTarget = "en";
		c.chatTimestamps = true;
		c.chatStack = true;
		c.chatOff = false;
		// Saved chat from earlier runs would be put back above (and shift) the lines under test.
		c.chatPersistent = false;
		c.emojiButton = true;
		ChatTranslate.reset();
		ChatTranslate.useService((text, target) -> {
			note("service asked: '" + text + "' -> " + target);
			if (text.equals(SENDER_BODY)) return new TranslationService.Result("hello friends, how are you?", "es");
			return new TranslationService.Result("EN: " + text.replace("frase", "sentence"), "es");
		});
		game.addSender("Steve", SENDER_BODY);
		game.add(WRAP);
		game.add(GERMAN);
		game.add(LAST);
		game.openChat();
		game.later(2, () -> hoverSender(game));
	}

	private static int[] rowOf(Game game, String text) {
		for (int y = game.height() - 1; y > game.height() / 3; y--) {
			ChatTranslate.Hover h = game.hover(10, y);
			if (h != null && text.equals(h.text)) return new int[] {10, y};
		}
		return null;
	}

	/**
	 * Put the cursor on the message, then on its button, and click it. Located afresh each time: every
	 * screenshot posts a chat line, which moves the messages up.
	 */
	private static void clickButtonOf(final Game game, final String text, final String shotOnButton, final Runnable then) {
		final int[] at = rowOf(game, text);
		check(at != null, "'" + cut(text) + "' is on screen");
		if (at == null) {
			end(game);
			return;
		}
		game.cursor(at[0], at[1]);
		game.later(1, () -> {
			int[] b = ChatTranslate.button();
			check(b != null && text.equals(ChatTranslate.buttonMessage()), "the button shows for '" + cut(text) + "'");
			if (b == null) {
				end(game);
				return;
			}
			game.cursor(b[0] + b[2] / 2, b[1] + b[3] / 2);
			game.later(1, () -> {
				int[] on = ChatTranslate.button();
				check(on != null && text.equals(ChatTranslate.buttonMessage()), "the button stays while the mouse is on it");
				if (shotOnButton != null) {
					game.shot(shotOnButton);
					// The screenshot's chat line moves everything: find the button again.
					game.later(2, () -> clickButtonOf(game, text, null, then));
					return;
				}
				// A real click: the game's own mouse handling (MouseHandler on Fabric, the chat screen on 1.8.9–1.12.2).
				ChatCopy.Data message = game.hover(at[0], at[1]).data;
				String before = sig(message);
				ArcticClient.platform().mouseButton(0, true);
				ArcticClient.platform().mouseButton(0, false);
				check(on != null && !before.equals(sig(message)), "a real click on the button acts (" + before + " -> " + sig(message) + ")");
				then.run();
			});
		});
	}

	private static ChatTranslate.Entry entry(Game game, String text) {
		int[] row = rowOf(game, text);
		return row == null ? null : ChatTranslate.entry(game.hover(row[0], row[1]).data);
	}

	private static String sig(ChatCopy.Data message) {
		ChatTranslate.Entry e = ChatTranslate.entry(message);
		return e == null ? "none" : e.state + (e.original ? "/original" : "");
	}

	private static String cut(String text) {
		String plain = ChatTranslate.strip(text);
		return plain.length() > 24 ? plain.substring(0, 24) + "…" : plain;
	}

	private static void hoverSender(final Game game) {
		int[] at = rowOf(game, SENDER);
		check(at != null, "the sender message is under some row of the open chat");
		if (at == null) {
			end(game);
			return;
		}
		final ChatTranslate.Hover h = game.hover(at[0], at[1]);
		note("sender hover: endX=" + h.endX + " top=" + h.top + " bottom=" + h.bottom + " chatRight=" + h.chatRight);
		// The wrapped message: its first and last rows both put the button on the last row.
		int[] wrapTop = null;
		int[] wrapBottom = null;
		for (int y = game.height() - 1; y > game.height() / 3; y--) {
			ChatTranslate.Hover w = game.hover(10, y);
			if (w != null && WRAP_PLAIN.equals(w.text)) {
				if (wrapBottom == null) wrapBottom = new int[] {10, y};
				wrapTop = new int[] {10, y};
			}
		}
		check(wrapTop != null && wrapBottom != null && wrapTop[1] < wrapBottom[1] - 4, "the long message wraps onto more rows");
		final int[] top = wrapTop;
		if (wrapTop != null && wrapBottom != null) {
			ChatTranslate.Hover a = game.hover(wrapTop[0], wrapTop[1]);
			ChatTranslate.Hover b = game.hover(wrapBottom[0], wrapBottom[1]);
			check(a.top == b.top && a.bottom == b.bottom && a.endX == b.endX, "hovering any row of a wrapped message anchors on its last row");
			check(b.bottom > wrapBottom[1] - 1 && b.top <= wrapBottom[1], "the anchor row is the bottom row");
		}
		game.cursor(at[0], at[1]);
		game.later(1, () -> {
			int[] button = ChatTranslate.button();
			check(button != null && SENDER.equals(ChatTranslate.buttonMessage()), "the button shows while the message is hovered");
			if (button != null) {
				check(Math.abs(button[0] - (h.endX + 2)) <= 1, "the button sits right after the message's end (x=" + button[0] + ")");
				check(button[1] >= h.top - 1 && button[1] + button[3] <= h.bottom + 2, "the button is on the message's row");
			}
			// Off the chat: no button.
			game.cursor(game.width() / 2, game.height() / 4);
			game.later(1, () -> {
				check(ChatTranslate.button() == null, "no button when no message is under the mouse");
				if (top == null) {
					game.shot("hover");
					game.later(2, () -> clickButtonOf(game, SENDER, "button-tooltip", () -> game.later(2, () -> translated(game))));
					return;
				}
				// The top row of the wrapped message: the button is on its last row.
				game.cursor(top[0], top[1]);
				game.later(1, () -> {
					check(ChatTranslate.button() != null && WRAP_PLAIN.equals(ChatTranslate.buttonMessage())
							&& ChatTranslate.button()[1] > top[1] + 4, "hovering the first row of a long message shows the button on its last row");
					game.shot("hover-wrapped");
					game.later(2, () -> {
						int[] at2 = rowOf(game, SENDER);
						game.cursor(at2[0], at2[1]);
						game.later(1, () -> {
							game.shot("hover");
							game.later(2, () -> clickButtonOf(game, SENDER, "button-tooltip", () -> game.later(2, () -> translated(game))));
						});
					});
				});
			});
		});
	}

	/** The chat as one string, oldest first: wrapped rows joined, stamp spacers (private-use glyphs) dropped. */
	private static String joined(Game game) {
		java.util.List<String> lines = new java.util.ArrayList<String>(game.lines());
		java.util.Collections.reverse(lines);
		StringBuilder b = new StringBuilder();
		for (String line : lines) {
			for (char ch : ChatTranslate.strip(line).toCharArray()) {
				if (Character.getType(ch) != Character.PRIVATE_USE) b.append(ch);
			}
			b.append(' ');
		}
		return b.toString().replaceAll("\\s+", " ");
	}

	private static void translated(final Game game) {
		String chat = joined(game);
		ChatTranslate.Entry e = entry(game, SENDER);
		check(e != null && e.state == ChatTranslate.State.DONE, "the translation arrived (" + (e == null ? "none" : e.state) + ")");
		check(chat.contains("<Steve> hello friends, how are you?"), "the translation replaced the message, sender kept");
		check(!chat.contains(SENDER_BODY), "the original body is gone from the chat");
		note("chat now: " + chat);
		game.shot("translated");
		// The translated message (its end moved): click again for the original.
		game.later(2, () -> clickButtonOf(game, SENDER, "translated-tooltip", () -> game.later(1, () -> {
			String back = joined(game);
			check(back.contains(SENDER) && !back.contains("hello friends"), "a second click shows the original");
			game.shot("original");
			game.later(2, () -> wrapped(game));
		})));
	}

	private static void wrapped(final Game game) {
		clickButtonOf(game, WRAP_PLAIN, null, () -> game.later(2, () -> {
			String chat = joined(game);
			check(chat.contains("[VIP] Alex: EN: esta es una sentence bastante larga"), "the long message is translated with its rank and name kept");
			check(!chat.contains("esta es una frase bastante"), "the long message's original body is gone");
			game.shot("translated-wrapped");
			ArcticClient.config().chatTranslateMode = ChatTranslate.MODE_BELOW;
			ChatTranslate.changed();
			game.later(2, () -> {
				String below = joined(game);
				check(below.contains("esta es una frase bastante larga") && below.contains("» EN: esta es una sentence"),
						"'line under it' shows the original and the translation");
				note("chat now: " + below);
				game.shot("below");
				game.later(2, () -> real(game));
			});
		}));
	}

	private static void real(final Game game) {
		if (!Boolean.getBoolean("arctic.translate.real")) {
			note("real request: skipped (-Darctic.translate.real=true to send one)");
			settings(game);
			return;
		}
		ChatTranslate.useService(null);
		// Nothing the stand-in answered may be reused.
		ChatTranslate.reset();
		ArcticClient.config().chatTranslateMode = ChatTranslate.MODE_REPLACE;
		ChatTranslate.changed();
		game.later(1, () -> clickButtonOf(game, GERMAN, null, () -> game.later(6, () -> {
			ChatTranslate.Entry e = entry(game, GERMAN);
			String state = e == null ? "none" : e.state + " text='" + e.text + "' source=" + e.source + " error=" + e.error;
			note("real request: " + state);
			check(e != null && (e.state == ChatTranslate.State.DONE || e.state == ChatTranslate.State.FAILED),
					"the real request answered within the 5 s limit");
			if (e != null && e.state == ChatTranslate.State.DONE) {
				check(joined(game).contains(e.text), "the real translation is in the chat");
			}
			game.shot("real");
			game.later(2, () -> settings(game));
		})));
	}

	private static void settings(final Game game) {
		game.openSettings();
		game.later(5, () -> {
			game.shot("settings");
			end(game);
		});
	}

	private static void end(Game game) {
		ChatTranslate.useService(null);
		note("CHAT_TRANSLATE " + (failed == 0 ? "OK" : "FAILED (" + failed + ")"));
		log.close();
		game.finish(failed == 0);
	}

	private static void check(boolean ok, String what) {
		if (!ok) failed++;
		note((ok ? "PASS " : "FAIL ") + what);
	}

	private static void note(String line) {
		System.out.println("chattranslate " + version + " " + line);
		if (log != null) log.println(line);
	}
}
