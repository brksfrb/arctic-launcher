package com.arcticlauncher.client.feature;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolve chat arguments using the same localized formats that the game renders. */
public final class ChatFormats {
	private static final String[] KEYS = {
			"commands.message.display.outgoing", "chat.type.team.sent", "chat.type.text", "commands.message.display.incoming",
			"chat.type.team.text", "chat.type.emote", "chat.type.text.narrate", "chat.type.announcement"
	};
	private static final String TEAM = "\uE000", NAME = "\uE001", BODY = "\uE002";
	private final Map<String, Format> formats = new LinkedHashMap<>();

	public ChatFormats(BiFunction<String, Object[], String> render) {
		for (String key : KEYS) {
			boolean team = key.startsWith("chat.type.team.");
			Object[] args = team ? new Object[] {TEAM, NAME, BODY} : new Object[] {NAME, BODY};
			// Old games can lack a key. A resource pack can also omit or repeat placeholders.
			// Only an unambiguous pair can be recovered from a flattened line.
			String template = ChatTranslate.strip(render.apply(key, args));
			if (once(template, NAME) && once(template, BODY) && (!team || once(template, TEAM))) {
				formats.put(key, new Format(key, template, team));
			}
		}
	}

	private static boolean once(String template, String token) {
		int first = template.indexOf(token);
		return first >= 0 && template.indexOf(token, first + 1) < 0;
	}

	private static boolean outgoing(String key) {
		return "commands.message.display.outgoing".equals(key) || "chat.type.team.sent".equals(key);
	}

	private static final class Format {
		final boolean outgoing;
		final int name;
		final String beforeBody;
		final Pattern flat;

		Format(String key, String template, boolean team) {
			outgoing = outgoing(key);
			name = team ? 1 : 0;
			beforeBody = template.substring(0, template.indexOf(BODY));
			// Quote the locale's punctuation verbatim. Named groups also work for reordered arguments.
			String regex = Pattern.quote(template).replace(TEAM, "\\E.{1,64}?\\Q")
					.replace(NAME, "\\E(?<sender>.{1,64}?)\\Q").replace(BODY, "\\E(?<body>.+)\\Q");
			flat = Pattern.compile(regex, Pattern.DOTALL);
		}
	}

	public ChatTranslate.Source source(String text, String key, Object[] args, Function<Object, String> visible,
			Function<Object, String> insertion) {
		if (outgoing(key)) return ChatTranslate.Source.OUTGOING;
		String plain = ChatTranslate.strip(text);
		Format f = formats.get(key);
		if (f == null || args == null || args.length <= f.name + 1) return flattened(plain);
		String name = ChatTranslate.strip(visible.apply(args[f.name]));
		String account = insertion.apply(args[f.name]);
		String body = ChatTranslate.strip(visible.apply(args[f.name + 1]));
		// Expand only the template prefix. A sibling, the sender and even the team can repeat the body.
		int start = f.beforeBody.length();
		if (f.beforeBody.contains(NAME)) start += name.length() - NAME.length();
		if (f.beforeBody.contains(TEAM)) start += ChatTranslate.strip(visible.apply(args[0])).length() - TEAM.length();
		String sender = account == null || account.isEmpty() ? name : account;
		return plain.startsWith(body, start) ? new ChatTranslate.Source(sender, start, start + body.length())
				: new ChatTranslate.Source(sender, -1, -1);
	}

	/** Old archives and servers that send literals have no argument tree. */
	public ChatTranslate.Source flattened(String plain) {
		for (Map.Entry<String, Format> entry : formats.entrySet()) {
			Format format = entry.getValue();
			Matcher m = format.flat.matcher(plain);
			if (!m.matches()) continue;
			// Don't let a wildcard absorb a server prefix and take the sender from a quote
			// in the body. A real "[team] <name> " still ends at the same boundary.
			int prefix = ChatTranslate.prefixLength(plain);
			if (prefix > 0 && (m.end("sender") > prefix || m.start("body") > prefix
					|| entry.getKey().equals("chat.type.announcement"))) continue;
			if (format.outgoing) return ChatTranslate.Source.OUTGOING;
			return new ChatTranslate.Source(m.group("sender"), m.start("body"), m.end("body"));
		}
		return null;
	}

	// Older archives have no locale. Only recognize explicit whisper headers with
	// a plain account name. Leave unknown lines to the active game's formats and prefixes.
	private static final String ACCOUNT = "[A-Za-z0-9_]{1,16}"; // i18n-ignore
	private static final Pattern OLD_INCOMING = Pattern.compile("^(" + ACCOUNT + ")" + alternatives(
			" whispers to you: ", " sana fısıldıyor: ", " size fısıldıyor: ", " flüstert dir zu: ", // i18n-ignore
			" vous chuchote : ", " te susurra: ", " sussurrou para você: ", " sussurrou para ti: ", " sussurrou-te: ", // i18n-ignore
			" ti ha sussurrato: ", " fluistert naar jou: ", " szepcze do ciebie: ", " прошептал вам: ", // i18n-ignore
			" шепчет вам: ", " шепоче до вас: ", "悄悄地对你说：", " 悄悄對您說： ", " 悄悄對您說：", // i18n-ignore
			" にささやかれました: ", "にささやかれました：", "의 메시지: ", "에게서 받은 귓속말: ", " يهمس لك: ", // i18n-ignore
			" ti pošeptal: ", " viskar till dig: ", " berbisik kepada anda: ", " berbisik kepada Anda: ", // i18n-ignore
			" thì thầm tới bạn: ", " nói thầm với bạn: ", " चुपके से कहा: ")); // i18n-ignore
	private static final Pattern[] OLD_WRAPPED = {
			Pattern.compile("(" + ACCOUNT + ") te murmure « (.+) »", Pattern.DOTALL), // i18n-ignore
			Pattern.compile("आप (" + ACCOUNT + ") फुसफुसाते हुए: (.+)", Pattern.DOTALL) // i18n-ignore
	};
	private static final Pattern OLD_SENT_WRAPPED = Pattern.compile("आप " + ACCOUNT + ": .+ के लिए कानाफूसी", Pattern.DOTALL); // i18n-ignore
	private static final Pattern OLD_OUTGOING = Pattern.compile("^" + alternatives(
			"You whisper to %s: ", "%s'a fısıldadın: ", "%s kişisine fısıldadınız: ", "Du flüsterst %s zu: ", // i18n-ignore
			"À %s: ", "Vous chuchotez à %s : ", "Le has susurrado a %s: ", "Você sussurrou para %s: ", "Sussurraste para %s:", // i18n-ignore
			"Hai sussurrato a %s: ", "Je fluistert naar %s: ", "Szepczesz do gracza %s: ", "Вы прошептали %s: ", // i18n-ignore
			"Ви шепочете до %s: ", "你悄悄地对%s说：", "您悄悄對%s說：", "您悄悄對 %s 說：", // i18n-ignore
			"%s にささやきました: ", "%sにささやきました：", "%s에게 보낸 메시지: ", "%s에게 보낸 귓속말: ", // i18n-ignore
			"أنت الهمس إلى %s: ", "Zašeptal jsi hráči %s: ", "Hráči %s pošeptáno: ", "Du viskar till %s: ", // i18n-ignore
			"Anda berbisik kepada %s: ", "Bạn thì thầm tới %s: ", "Bạn nói thầm với %s: ", "आप चुपके से %s को कहा: ")); // i18n-ignore

	private static String alternatives(String... headers) {
		for (int i = 0; i < headers.length; i++) {
			headers[i] = Pattern.quote(headers[i]).replace("%s", "\\E" + ACCOUNT + "\\Q");
		}
		return "(?:" + String.join("|", headers) + ")";
	}

	static ChatTranslate.Source archivedWhisper(String plain) {
		if (OLD_OUTGOING.matcher(plain).find() || OLD_SENT_WRAPPED.matcher(plain).matches()) return ChatTranslate.Source.OUTGOING;
		Matcher m = OLD_INCOMING.matcher(plain);
		if (m.find()) return new ChatTranslate.Source(m.group(1), m.end(), plain.length());
		for (Pattern pattern : OLD_WRAPPED) {
			m = pattern.matcher(plain);
			if (m.matches()) return new ChatTranslate.Source(m.group(1), m.start(2), m.end(2));
		}
		return null;
	}
}
