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
			// A rank or a direct-message header can look just like the vanilla "[name] message".
			if (entry.getKey().equals("chat.type.announcement") && ChatTranslate.prefixLength(plain) > 0) continue;
			if (format.outgoing) return ChatTranslate.Source.OUTGOING;
			return new ChatTranslate.Source(m.group("sender"), m.start("body"), m.end("body"));
		}
		return null;
	}
}
