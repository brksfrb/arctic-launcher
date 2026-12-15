package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.notice.Notices;

import com.arcticlauncher.client.Lang;
/** Source-message metadata carried by the styles of every wrapped chat fragment. */
public final class ChatCopy {
	public interface Tagged {
		Data arctic$copyData();
		void arctic$copyData(Data data);
	}

	/** Identity is the message boundary, including when adjacent messages have identical text. */
	public static final class Data {
		public final String text;
		public final boolean target;
		public final boolean stamp;
		public final ChatTranslate.Source source;
		// Each wrapped message owns its layout, even if another has identical text but different events.
		String[] translationPieces;

		public Data(String text, boolean target) {
			this(text, target, false);
		}

		public Data(String text, boolean target, boolean stamp) {
			this(text, target, stamp, null);
		}

		public Data(String text, boolean target, boolean stamp, ChatTranslate.Source source) {
			this.source = source;
			this.stamp = stamp;
			this.text = text.replaceAll("§[0-9A-FK-ORa-fk-or]", "");
			this.target = target;
		}
	}

	private static long copiedNoticeAt;

	private ChatCopy() {}

	public static boolean enabled() {
		return ArcticClient.config() != null && ArcticClient.config().chatCopy && !ArcticClient.config().chatOff;
	}

	public static Data data(Object style) {
		return style instanceof Tagged ? ((Tagged) style).arctic$copyData() : null;
	}

	public static boolean click(Object style, int button, boolean shift) {
		Data data = data(style);
		if (!enabled() || data == null || !(button == 0 && data.target || button == 1 && shift)) {
			return false;
		}
		ArcticClient.platform().setClipboard(data.text);
		long now = System.currentTimeMillis();
		if (now - copiedNoticeAt >= 1000) {
			copiedNoticeAt = now;
			Notices.post(Lang.t("hud.copied"), Lang.t("hud.chat_message_copied_to_clipboard"));
		}
		return true;
	}
}
