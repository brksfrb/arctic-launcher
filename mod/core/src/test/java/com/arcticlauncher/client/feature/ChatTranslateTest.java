package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ChatTranslateTest {
	private static final ChatFormats FORMATS = new ChatFormats((key, a) -> {
		switch (key) {
			case "commands.message.display.incoming": return a[0] + " te murmure « " + a[1] + " »";
			case "commands.message.display.outgoing": return "À " + a[0] + ": " + a[1];
			case "chat.type.team.text": return a[0] + "・" + a[1] + "・" + a[2];
			case "chat.type.text": return "<" + a[0] + "> " + a[1];
			default: return key;
		}
	});

	@AfterEach
	void clean() {
		ChatTranslate.useService(null);
		ChatTranslate.reset();
	}

	@Test
	void senderPrefixIsKept() {
		assertEquals("<Steve> ".length(), ChatTranslate.prefixLength("<Steve> hola amigos"));
		assertEquals("[VIP] Steve: ".length(), ChatTranslate.prefixLength("[VIP] Steve: hola amigos"));
		assertEquals("[Guild] [MVP+] Alex_01: ".length(), ChatTranslate.prefixLength("[Guild] [MVP+] Alex_01: wie geht's"));
		assertEquals("Steve：".length(), ChatTranslate.prefixLength("Steve：你好"));
		assertEquals("Steve » ".length(), ChatTranslate.prefixLength("Steve » merhaba"));
		assertEquals("[Steve -> me] ".length(), ChatTranslate.prefixLength("[Steve -> me] bonjour"));
		assertEquals("From Notch: ".length(), ChatTranslate.prefixLength("From Notch: ciao"));
		// No sender: everything is translated.
		assertEquals(0, ChatTranslate.prefixLength("Bienvenue sur le serveur"));
		assertTrue(ChatTranslate.fromOther("<Steve> 123"));
		assertTrue(ChatTranslate.fromOther("<Steve> 😀"));
		assertEquals("hola amigos", ChatTranslate.body("§7<§bSteve§7> §fhola amigos "));
	}

	@Test
	void localizedSenderAndBodyUseVanillaArguments() {
		String line = "Steve te murmure « hola »";
		ChatTranslate.Source incoming = FORMATS.source(line, "commands.message.display.incoming",
				new Object[] {"Steve", "hola"}, String::valueOf, arg -> null);
		assertTrue(ChatTranslate.fromOther(line, incoming, "Alex"));
		assertEquals(false, ChatTranslate.fromOther(line, incoming, "steve"));
		ChatCopy.Data data = new ChatCopy.Data(line, false, false, incoming);
		List<ChatTranslate.Run<String>> in = runs(line, "chat");
		ChatTranslate.index(in, data);
		assertEquals("hola", ChatTranslate.payload(data.translationPieces));
		assertEquals("[chat]Steve te murmure « [chat]hello[chat] »",
				join(ChatTranslate.rewrite(in, line, incoming, new String[] {"hello"}, ChatTranslate.MODE_REPLACE)));
		ChatTranslate.Source team = FORMATS.source("Alex・Alias・😀", "chat.type.team.text",
				new Object[] {"Alex", "Alias", "😀"}, String::valueOf, arg -> "Steve");
		assertTrue(ChatTranslate.fromOther("Alex・Alias・😀", team, "Alex"));
		assertEquals(false, ChatTranslate.fromOther("Alex・Alias・😀", team, "Steve"));
	}

	@Test
	void outgoingWhispersNeverUseTheRecipientAsSender() {
		ChatTranslate.Source sent = FORMATS.source("À Steve: hola", "commands.message.display.outgoing",
				new Object[] {"Steve", "hola"}, String::valueOf, arg -> null);
		assertEquals(false, ChatTranslate.fromOther("À Steve: hola", sent, "Alex"));
		assertEquals(false, ChatTranslate.fromOther("§7To Steve: hola"));
		assertEquals(false, ChatTranslate.fromOther("[me -> Steve] hola"));
		assertEquals(false, ChatTranslate.fromOther("[Alex -> Steve] hola", null, "Alex"));
		assertTrue(ChatTranslate.fromOther("[Steve -> Alex] hola", null, "Alex"));
		assertTrue(ChatTranslate.fromOther("From Steve: hola"));
	}

	@Test
	void flattenedMessagesUseLocalizedTemplatesAndSenderOnly() {
		String line = "Steve te murmure « Alex »";
		ChatTranslate.Source source = FORMATS.source("§7" + line, null, null, String::valueOf, arg -> null);
		assertTrue(ChatTranslate.fromOther(line, source, "Alex"));
		assertEquals(false, ChatTranslate.fromOther(line, source, "Steve"));
		assertEquals("Alex", line.substring(source.start, source.end));
		assertEquals(false, ChatTranslate.fromOther("À Steve: hola", FORMATS.flattened("À Steve: hola"), "Alex"));
		assertTrue(ChatTranslate.fromOther("Alex・Steve・hola", FORMATS.flattened("Alex・Steve・hola"), "Alex"));
		ChatFormats reversed = new ChatFormats((key, a) -> key.equals("chat.type.text") ? a[1] + "（" + a[0] + "）" : key);
		ChatTranslate.Source reordered = reversed.flattened("hola（Steve）");
		assertEquals("Steve", reordered.sender);
		assertEquals(0, reordered.start);
		assertEquals(4, reordered.end);
	}

	@Test
	void flattenedChatKeepsTheOuterSenderAndRankedPrefixes() {
		ChatFormats formats = new ChatFormats((key, a) -> {
			switch (key) {
				case "chat.type.text": return "<" + a[0] + "> " + a[1];
				case "chat.type.team.text": return a[0] + " <" + a[1] + "> " + a[2];
				case "chat.type.announcement": return "[" + a[0] + "] " + a[1];
				default: return key;
			}
		});
		for (String prefix : new String[] {"Alex: ", "<Alex> ", "[VIP] Alex: ", "[Alex -> me] "}) {
			for (String body : new String[] {"quoting <Steve> hola", "<Steve> hola"}) {
				String line = prefix + body;
				ChatTranslate.Source source = formats.flattened(line);
				assertEquals(false, ChatTranslate.fromOther(line, source, "Alex"), line);
				assertTrue(ChatTranslate.fromOther(line, source, "Steve"), line);
				ChatCopy.Data data = new ChatCopy.Data(line, false, false, source);
				ChatTranslate.index(runs(line, "chat"), data);
				assertEquals(body, ChatTranslate.payload(data.translationPieces), line);
			}
		}
		String team = "[Alex] <Steve> hola";
		assertTrue(ChatTranslate.fromOther(team, formats.flattened(team), "Alex"));
		assertEquals(false, ChatTranslate.fromOther(team, formats.flattened(team), "Steve"));
		String direct = "[Steve -> Alex] hola";
		assertTrue(ChatTranslate.fromOther(direct, formats.flattened(direct), "Alex"));
	}

	@Test
	void archivedWhispersRecoverSenderAndBodyWithoutTheOriginalLocale() {
		for (String line : new String[] {"Steve vous chuchote : hola", "Steve te murmure « hola »",
				"Steve sana fısıldıyor: hola", "Steve size fısıldıyor: hola", "Steve悄悄地对你说：hola",
				"Steveにささやかれました：hola", "Steve flüstert dir zu: hola", "आप Steve फुसफुसाते हुए: hola"}) {
			String formatted = "§r§@minecraft:default;§#aaaaaa" + line.replace("hola", "§ahola");
			PersistentChat.Entry old = new PersistentChat.Entry(1, null, formatted, false);
			ChatTranslate.Source source = old.replaySource();
			assertEquals("Steve", source.sender, line);
			assertTrue(ChatTranslate.fromOther(line, source, "Alex"), line);
			assertEquals(false, ChatTranslate.fromOther(line, source, "Steve"), line);
			assertEquals("hola", line.substring(source.start, source.end), line);
			assertEquals(formatted, old.text);
		}
		for (String outgoing : new String[] {"Vous chuchotez à Steve : quoting <Alex> hola", "आप Steve: hola के लिए कानाफूसी"}) {
			assertEquals(ChatTranslate.Source.OUTGOING, new PersistentChat.Entry(1, null, outgoing, false).replaySource());
		}
		String line = "Steve te susurra: hola";
		assertNull(new PersistentChat.Entry(1, null, "Alex: " + line, false).replaySource());
		assertNull(new PersistentChat.Entry(1, null, "Server restart in: 5", false).replaySource());
		assertEquals(ChatTranslate.Source.OUTGOING,
				new PersistentChat.Entry(1, null, line, false, ChatTranslate.Source.OUTGOING).replaySource());
	}

	@Test
	void repeatedBodyIsReplacedOnlyAtItsArgument() {
		for (String sender : new String[] {"Steve", "hola"}) {
			String prefix = "<" + sender + "> ";
			String text = prefix + "hola [hola]";
			ChatTranslate.Source source = FORMATS.source(text, "chat.type.text",
					new Object[] {sender, "hola"}, String::valueOf, arg -> null);
			List<ChatTranslate.Run<String>> in = runs(prefix, "name", "§ahola", "body", " [hola]", "suffix");
			assertEquals("[name]" + prefix + "[body]§ahello[suffix] [hola]",
					join(ChatTranslate.rewrite(in, text, source, new String[] {"hello"}, ChatTranslate.MODE_REPLACE)));
		}
	}

	@Test
	void failureNoticesNeverInheritServerActions() {
		String line = "<Steve> hola";
		List<ChatTranslate.Run<String>> in = runs("<Steve> ", "name");
		in.add(run("§ahola", "click+hover+insertion", true, 0x55FF55));
		for (String error : new String[] {"Translation limit reached. Try again later.", "Timed out"}) {
			List<ChatTranslate.Run<String>> out = ChatTranslate.note(in, line, FORMATS.flattened(line), error);
			assertEquals(in, out.subList(0, in.size()));
			ChatTranslate.Run<String> notice = out.get(in.size());
			assertNull(notice.style);
			assertEquals("\n§8» §c" + error, notice.text);
		}
	}

	@Test
	void fullyInteractiveBodyTranslatesWithEventsAndIndependentDisplayState() throws Exception {
		String text = "<Steve> hola :heart:";
		AtomicInteger calls = new AtomicInteger();
		AtomicReference<String> sent = new AtomicReference<>();
		ChatTranslate.useService((body, target) -> {
			calls.incrementAndGet();
			sent.set(body);
			return new TranslationService.Result("hello", "");
		});
		List<ChatTranslate.Run<String>> in = runs("<Steve> ", "name");
		in.add(run("§ahola :heart:", "click+hover", true, -1));
		ChatCopy.Data interactive = new ChatCopy.Data(text, false);
		ChatCopy.Data plain = new ChatCopy.Data(text, false);
		ChatTranslate.index(in, interactive);
		ChatTranslate.index(runs(text, "plain"), plain);
		ChatTranslate.toggle(interactive);
		waitFor(() -> ChatTranslate.entry(interactive).state == ChatTranslate.State.DONE);
		assertEquals("hola", sent.get());
		for (int mode : new int[] {ChatTranslate.MODE_REPLACE, ChatTranslate.MODE_BELOW}) {
			String out = join(ChatTranslate.rewrite(in, text, ChatTranslate.entry(interactive).parts, mode));
			assertTrue(out.contains("[click+hover]§ahello") && out.contains(":heart:"), out);
		}
		assertNull(ChatTranslate.entry(plain));
		ChatTranslate.toggle(plain);
		assertEquals(ChatTranslate.State.DONE, ChatTranslate.entry(plain).state);
		ChatTranslate.toggle(interactive);
		assertTrue(ChatTranslate.entry(interactive).original);
		assertEquals(false, ChatTranslate.entry(plain).original);
		assertEquals(1, calls.get());
	}

	@Test
	void emptyLayoutDoesNotClaimSameLanguageOrBlockAnIdenticalLine() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		ChatTranslate.useService((body, target) -> {
			calls.incrementAndGet();
			return new TranslationService.Result("hello", "");
		});
		String line = "<Steve> :heart: hola";
		ChatCopy.Data empty = new ChatCopy.Data(line, false, false, new ChatTranslate.Source("Steve", 8, 15));
		ChatTranslate.index(runs(line, "event"), empty);
		ChatTranslate.toggle(empty);
		assertEquals(ChatTranslate.State.EMPTY, ChatTranslate.entry(empty).state);
		assertEquals(0, calls.get());
		ChatCopy.Data other = new ChatCopy.Data(line, false);
		ChatTranslate.toggle(other);
		waitFor(() -> ChatTranslate.entry(other).state == ChatTranslate.State.DONE);
		assertEquals(1, calls.get());
	}

	@Test
	void pickerCoversTheButtonWithoutStartingATranslation() throws Exception {
		java.lang.reflect.Field field = com.arcticlauncher.client.ArcticClient.class.getDeclaredField("config");
		field.setAccessible(true);
		Object previous = field.get(null);
		com.arcticlauncher.client.config.ClientConfig config = new com.arcticlauncher.client.config.ClientConfig();
		field.set(null, config);
		EmojiPicker.closed();
		try {
			EmojiPicker.Cell cell = EmojiPicker.layout().get(0);
			int x = 640 - EmojiPicker.panelWidth() - 4 + cell.x + 2;
			int y = 360 - 14 - EmojiPicker.panelHeight() - 4 + cell.y + 2;
			ChatCopy.Data data = new ChatCopy.Data("<Steve> hola", false);
			ChatTranslate.Hover hover = new ChatTranslate.Hover(data, x - 2, y, y + 10, 640);
			EmojiPicker.click(config, 630, 349, 640, 360);
			ChatTranslate.render(null, hover, x, y, 640, 360);
			assertNull(ChatTranslate.button());
			assertEquals(false, ChatTranslate.click(x, y, 0));
			assertEquals(cell.emote.shortcode(), EmojiPicker.click(config, x, y, 640, 360));
			assertNull(ChatTranslate.entry(data));
		} finally {
			EmojiPicker.closed();
			field.set(null, previous);
		}
	}

	@Test
	void recognizedEmotesStayLocalAndKeepTheirStyles() {
		assertEquals("hola\nmundo", ChatTranslate.body("<Steve> hola :heart::coffee: mundo"));
		String text = "<Steve> hola :HEART: mundo :+1: :unknown:";
		List<ChatTranslate.Run<String>> in = runs("<Steve> hola ", "text", ":HEART:", "red", " mundo :+1: :unknown:", "text");
		ChatCopy.Data data = new ChatCopy.Data(text, false);
		ChatTranslate.index(in, data);
		assertEquals("hola\nmundo\n:unknown:", ChatTranslate.payload(data.translationPieces));
		for (int mode : new int[] {ChatTranslate.MODE_BELOW, ChatTranslate.MODE_REPLACE}) {
			String out = join(ChatTranslate.rewrite(in, text, new String[] {"hello", "world", "other"}, mode));
			assertTrue(out.contains("[red]:HEART:") && out.contains(":+1:") && out.contains("world"), out);
		}
		data = new ChatCopy.Data("<Steve> :heart:", false);
		ChatTranslate.index(runs(data.text, "chat"), data);
		assertEquals(0, data.translationPieces.length);
	}

	@Test
	void retryAfterCanExceedTheLocalBackoffCap() {
		assertEquals(300, ChatTranslate.backOff(300));
		for (int i = 0; i < 10; i++) ChatTranslate.backOff(0);
		assertEquals(120, ChatTranslate.backOff(0));
	}

	@Test
	void gameLanguageToTarget() {
		assertEquals("en", ChatTranslate.gameTarget("en_us"));
		assertEquals("tr", ChatTranslate.gameTarget("tr_tr"));
		assertEquals("zh-CN", ChatTranslate.gameTarget("zh_cn"));
		assertEquals("zh-TW", ChatTranslate.gameTarget("zh_tw"));
		assertEquals("pt", ChatTranslate.gameTarget("pt_BR"));
		assertEquals("en", ChatTranslate.gameTarget(null));
		assertEquals(0, ChatTranslate.targetIndex(""));
		assertEquals("de", ChatTranslate.TARGETS[ChatTranslate.targetIndex("DE")]);
	}

	private static List<ChatTranslate.Run<String>> runs(String... textStyle) {
		List<ChatTranslate.Run<String>> out = new ArrayList<ChatTranslate.Run<String>>();
		for (int i = 0; i < textStyle.length; i += 2) out.add(new ChatTranslate.Run<String>(textStyle[i], textStyle[i + 1]));
		return out;
	}

	private static String join(List<ChatTranslate.Run<String>> runs) {
		StringBuilder b = new StringBuilder();
		for (ChatTranslate.Run<String> r : runs) b.append('[').append(r.style).append(']').append(r.text);
		return b.toString();
	}

	@Test
	void replaceKeepsStampSenderAndCount() {
		List<ChatTranslate.Run<String>> in = runs("[12:00] ", "stamp", "» ", "mention", "<Steve> hola amigos", "body", " (x3)", "count");
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, "<Steve> hola amigos", "hello friends", ChatTranslate.MODE_REPLACE);
		assertEquals("[stamp][12:00] [mention]» [body]<Steve> [body]hello friends[count] (x3)", join(out));
	}

	@Test
	void replaceCarriesInlineCodes() {
		// Server-style text: the colour is in the string, not the style.
		List<ChatTranslate.Run<String>> in = runs("§7[§bVIP§7] §eSteve§7: §fhola", "body");
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, "[VIP] Steve: hola", "hello", ChatTranslate.MODE_REPLACE);
		assertEquals("[body]§7[§bVIP§7] §eSteve§7: [body]§fhello", join(out));
	}

	@Test
	void belowAddsALine() {
		List<ChatTranslate.Run<String>> in = runs("<Steve> ", "name", "hola", "body");
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, "<Steve> hola", "hello", ChatTranslate.MODE_BELOW);
		assertEquals("[name]<Steve> [body]hola[body]\n§8» [body]hello", join(out));
	}

	@Test
	void mixedInlineAndComponentStylesSurviveBothModes() throws Exception {
		String line = "<Alex> Hola mundo hoy";
		List<ChatTranslate.Run<String>> in = runs("<Alex> §cHola §f§lmundo", "chat", " hoy", "italic");
		AtomicReference<String> sent = new AtomicReference<>();
		ChatTranslate.useService((text, target) -> {
			sent.set(text);
			return new TranslationService.Result("Hello\nworld\ntoday", "");
		});
		ChatCopy.Data data = new ChatCopy.Data(line, false);
		ChatTranslate.index(in, data);
		ChatTranslate.toggle(data);
		waitFor(() -> ChatTranslate.entry(data).state == ChatTranslate.State.DONE);
		assertEquals("Hola\nmundo\nhoy", sent.get());
		String[] parts = ChatTranslate.entry(data).parts;
		for (int mode : new int[] {ChatTranslate.MODE_REPLACE, ChatTranslate.MODE_BELOW}) {
			String out = join(ChatTranslate.rewrite(in, line, parts, mode));
			assertTrue(out.contains("[chat]§cHello") && out.contains("[chat]§f§lworld") && out.endsWith("[italic]today"), out);
		}
		String merged = join(ChatTranslate.rewrite(in, line, "Hello world today", ChatTranslate.MODE_REPLACE));
		assertTrue(merged.contains("§cHello") && merged.contains("§f§lworld") && merged.endsWith("[italic]today"), merged);
	}

	@Test
	void unknownTextIsLeftAlone() {
		assertNull(ChatTranslate.rewrite(runs("something else", "s"), "hola", "hello", ChatTranslate.MODE_REPLACE));
		// Nothing translated yet: nothing changes.
		assertNull(ChatTranslate.apply(runs("hola", "s"), new ChatCopy.Data("hola", false)));
	}

	@Test
	void codesAndCuts() {
		assertEquals("§c§l", ChatTranslate.codesBefore("§a§lx§c§ly", 1));
		assertEquals("", ChatTranslate.codesBefore("abc", 2));
		assertEquals("§ab", ChatTranslate.cut("a§abc", 1, 2));
	}

	@Test
	void googleAnswerParsed() throws IOException {
		TranslationService.Result r = TranslationService.Google.parse(
				"[[[\"Hello \",\"Hola \",null,null,10],[\"friends\",\"amigos\",null,null,10]],null,\"es\",null,null,null,1.0]");
		assertEquals("Hello friends", r.text);
		assertEquals("es", r.source);
		assertThrows(IOException.class, () -> TranslationService.Google.parse("<html>rate limited</html>"));
	}

	@Test
	void arcticAnswerParsed() throws IOException {
		TranslationService.Result r = TranslationService.Arctic.parse("{\"text\":\"Hallo\",\"source\":\"en\"}");
		assertEquals("Hallo", r.text);
		assertEquals("en", r.source);
		assertThrows(IOException.class, () -> TranslationService.Arctic.parse("{\"error\":\"quota\"}"));
	}

	private interface Handler {
		void handle(com.sun.net.httpserver.HttpExchange x) throws IOException;
	}

	private static HttpServer serve(Handler h) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", x -> {
			try {
				h.handle(x);
			} finally {
				x.close();
			}
		});
		server.start();
		return server;
	}

	private static void reply(com.sun.net.httpserver.HttpExchange x, int status, String body) throws IOException {
		byte[] b = body.getBytes(StandardCharsets.UTF_8);
		x.sendResponseHeaders(status, b.length);
		try (OutputStream out = x.getResponseBody()) {
			out.write(b);
		}
	}

	@Test
	void googleEndpointOverHttp() throws Exception {
		AtomicReference<String> query = new AtomicReference<String>();
		HttpServer server = serve(x -> {
			query.set(URLDecoder.decode(x.getRequestURI().getRawQuery(), "UTF-8"));
			reply(x, 200, "[[[\"good morning\",\"günaydın\",null,null,1]],null,\"tr\"]");
		});
		try {
			TranslationService g = new TranslationService.Google("http://127.0.0.1:" + server.getAddress().getPort() + "/translate_a/single");
			TranslationService.Result r = g.translate("günaydın", "en");
			assertEquals("good morning", r.text);
			assertTrue(query.get().contains("client=gtx") && query.get().contains("sl=auto") && query.get().contains("tl=en")
					&& query.get().contains("dt=t") && query.get().contains("q=günaydın"), query.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	void arcticEndpointOverHttp() throws Exception {
		AtomicReference<String> sent = new AtomicReference<String>();
		HttpServer server = serve(x -> {
			sent.set(x.getRequestMethod() + " " + x.getRequestURI().getPath() + " "
					+ new String(readAll(x.getRequestBody()), StandardCharsets.UTF_8));
			reply(x, 200, "{\"text\":\"Bonjour\",\"source\":\"en\"}");
		});
		try {
			TranslationService a = TranslationService.forEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/translate");
			TranslationService.Result r = a.translate("Hello", "fr");
			assertEquals("Bonjour", r.text);
			assertEquals("POST /v1/translate {\"text\":\"Hello\",\"target\":\"fr\"}", sent.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	void missingRouteFallsBackOncePerSessionAndNeverForwardsToken() throws Exception {
		AtomicInteger posts = new AtomicInteger(), gets = new AtomicInteger();
		AtomicReference<String> token = new AtomicReference<>(), leaked = new AtomicReference<>();
		HttpServer server = serve(x -> {
			String auth = x.getRequestHeaders().getFirst("Authorization");
			if ("/v1/translate".equals(x.getRequestURI().getPath())) {
				posts.incrementAndGet();
				token.set(auth);
				reply(x, 404, "not deployed");
			} else {
				gets.incrementAndGet();
				if (auth != null) leaked.set(auth);
				reply(x, 200, "[[[\"Hello\"]]]");
			}
		});
		try {
			String base = "http://127.0.0.1:" + server.getAddress().getPort();
			TranslationService fallback = new TranslationService.Google(base + "/google");
			for (String line : new String[] {"hola", "bonjour"}) {
				TranslationService service = TranslationService.forEndpoint("", base + "/", "test", fallback);
				assertEquals("Hello", service.translate(line, "en").text);
			}
			assertEquals(1, posts.get());
			assertEquals(2, gets.get());
			assertEquals("Bearer test", token.get());
			assertNull(leaked.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	void overrideGetsNoCredentialsAnd429DoesNotFallBack() throws Exception {
		AtomicReference<String> token = new AtomicReference<>();
		HttpServer server = serve(x -> {
			token.set(x.getRequestHeaders().getFirst("Authorization"));
			x.getResponseHeaders().add("Retry-After", "60");
			reply(x, 429, "{}");
		});
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/custom";
			TranslationService service = TranslationService.forEndpoint(url, "https://example.invalid", "test",
					(text, target) -> { throw new AssertionError("unexpected fallback"); });
			assertEquals(60, assertThrows(TranslationService.RateLimited.class, () -> service.translate("hola", "en")).retryAfterSec);
			assertNull(token.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	void errorStatusIsReported() throws Exception {
		HttpServer server = serve(x -> reply(x, 429, "{\"error\":\"slow down\"}"));
		try {
			TranslationService a = TranslationService.forEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/translate");
			IOException e = assertThrows(IOException.class, () -> a.translate("Hello", "fr"));
			assertEquals("HTTP 429: slow down", e.getMessage());
		} finally {
			server.stop(0);
		}
	}

	private static byte[] readAll(java.io.InputStream in) throws IOException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		int n;
		while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
		return out.toByteArray();
	}

	@Test
	void requestIsAsyncCachedAndToggles() throws Exception {
		ChatCopy.Data first = new ChatCopy.Data("<Steve> hola amigos", false);
		ChatCopy.Data second = new ChatCopy.Data("<Alex> hola amigos", false);
		final AtomicInteger calls = new AtomicInteger();
		final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
		ChatTranslate.useService((text, target) -> {
			calls.incrementAndGet();
			try {
				release.await();
			} catch (InterruptedException e) {
				throw new IOException(e);
			}
			return new TranslationService.Result("hello friends", "es");
		});
		int before = ChatTranslate.generation();
		ChatTranslate.toggle(first);
		// The caller is never blocked: the answer is still held back.
		assertEquals(ChatTranslate.State.PENDING, ChatTranslate.entry(first).state);
		release.countDown();
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.DONE);
		assertEquals("hello friends", ChatTranslate.entry(first).text);
		assertTrue(ChatTranslate.generation() != before);
		// Same body from someone else: cached, no second request.
		ChatTranslate.toggle(second);
		waitFor(() -> ChatTranslate.entry(second).state == ChatTranslate.State.DONE);
		assertEquals(1, calls.get());
		// Clicking again shows the original.
		ChatTranslate.toggle(first);
		assertTrue(ChatTranslate.entry(first).original);
	}

	@Test
	void failureIsShownAndRetried() throws Exception {
		ChatCopy.Data first = new ChatCopy.Data("Guten Tag", false);
		final AtomicInteger calls = new AtomicInteger();
		ChatTranslate.useService((text, target) -> {
			if (calls.incrementAndGet() == 1) throw new java.net.SocketTimeoutException("Read timed out");
			return new TranslationService.Result("ok", "de");
		});
		ChatTranslate.toggle(first);
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.FAILED);
		ChatTranslate.toggle(first);
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.DONE);
		assertEquals(2, calls.get());
	}

	@Test
	void noNetworkUntilClickAndOneRequestPerClick() throws Exception {
		ChatCopy.Data first = new ChatCopy.Data("Guten Tag", false);
		final AtomicInteger calls = new AtomicInteger();
		ChatTranslate.useService((text, target) -> {
			calls.incrementAndGet();
			return new TranslationService.Result("hello", "de");
		});
		// Wrapping, indexing and the button check for many messages: nothing is sent.
		for (int i = 0; i < 200; i++) {
			String t = "<P" + i + "> Guten Tag mein Freund " + i;
			List<ChatTranslate.Run<String>> in = new ArrayList<ChatTranslate.Run<String>>();
			in.add(run(t, "m", false, -1));
			ChatTranslate.index(in, new ChatCopy.Data(t, false));
			ChatTranslate.fromOther(t);
		}
		assertEquals(0, calls.get());
		ChatTranslate.toggle(first);
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.DONE);
		ChatTranslate.toggle(first);
		assertEquals(1, calls.get());
	}

	@Test
	void ownMessagesInRankedFormsGetNoButton() {
		for (String line : new String[] {"<[VIP] Alex> hi", "<VIP Alex> hi", "【VIP】Alex: hi", "［VIP］Alex: hi",
				"Alex ❯ hi", "[VIP] Alex: hi", "<Alex> hi"}) {
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", true), line);
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", false), line);
		}
		assertTrue(ChatTranslate.eligible("<[VIP] Steve> hi", null, "Alex", true));
		assertTrue(ChatTranslate.eligible("【VIP】Steve: hi", null, "Alex", true));
		assertTrue(ChatTranslate.eligible("<VIP Alexander> hi", null, "Alex", true));
		assertTrue(ChatTranslate.eligible("Welcome Alex: enjoy your stay", null, "Alex", true));
		// Same shape as server text, so it keeps its button with the toggle on (and none with it off).
		assertTrue(ChatTranslate.eligible("VIP Alex: hi", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("VIP Alex: hi", null, "Alex", false));
	}

	@Test
	void buttonOnlyOnOtherPlayersMessages() {
		assertEquals(true, ChatTranslate.fromOther("<Steve> hallo welt"));
		assertEquals(true, ChatTranslate.fromOther("[VIP] Steve: hallo welt"));
		assertEquals(false, ChatTranslate.eligible("Server restarting soon", null, "Alex", false));
		assertEquals(false, ChatTranslate.fromOther(""));
	}

	@Test
	void serverMessagesToggleOn() {
		for (String line : new String[] {"Server restarting soon", "§6§lSale! §fAll ranks half price", "Welcome back, Alex",
				"[Quest] Bring me ten apples", "§e[NPC] Guard§f: Halt!"}) {
			assertTrue(ChatTranslate.eligible(line, null, "Alex", true), line);
		}
		// Player messages still work, own messages and non-text lines never do.
		assertTrue(ChatTranslate.eligible("<Steve> hallo welt", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("<Alex> hallo welt", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("hola", ChatTranslate.Source.OUTGOING, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("§7To Steve: hola", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("You whisper to Steve: hola", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("[me -> Steve] hola", null, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("[Alex -> Steve] hola", null, "Alex", true));
		for (String line : new String[] {"", "   ", "--------", "§8========", "§7¤ ¤ ¤", "12345", "-----\n=====", null}) {
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", true), String.valueOf(line));
		}
		assertEquals(false, ChatTranslate.eligible("--------", FORMATS.flattened("--------"), "Alex", true));
	}

	@Test
	void serverMessagesToggleOff() {
		for (String line : new String[] {"Server restarting soon", "§6§lSale! §fAll ranks half price", "Welcome back, Alex"}) {
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", false), line);
		}
		assertTrue(ChatTranslate.eligible("<Steve> hallo welt", null, "Alex", false));
		assertTrue(ChatTranslate.eligible("[VIP] Steve: hallo welt", null, "Alex", false));
		assertTrue(ChatTranslate.eligible("From Steve: hola", null, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("<Alex> hallo welt", null, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("§7To Steve: hola", null, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("hola", ChatTranslate.Source.OUTGOING, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("--------", null, "Alex", false));
	}

	@Test
	void configDefaultsToServerMessagesOn() {
		assertTrue(new com.arcticlauncher.client.config.ClientConfig().chatTranslateServerMessages);
		// An old saved file without the key keeps the default.
		com.arcticlauncher.client.config.ClientConfig old = new com.google.gson.Gson()
				.fromJson("{\"chatTranslate\":true}", com.arcticlauncher.client.config.ClientConfig.class);
		assertTrue(old.chatTranslateServerMessages);
	}

	@Test
	void multiLineMessages() {
		// A server box: several lines in one message, a divider among them.
		String text = "§8--------\n§6Event starts in five minutes\n§7Join with /event\n§8--------";
		assertTrue(ChatTranslate.eligible(text, null, "Alex", true));
		String[] pieces = null;
		ChatCopy.Data data = new ChatCopy.Data(text, false);
		ChatTranslate.index(runs(text, "gold"), data);
		pieces = data.translationPieces;
		String body = ChatTranslate.payload(pieces);
		assertTrue(body.contains("Event starts in five minutes") && body.contains("Join with /event"), body);
		assertEquals(false, body.contains("--"), body);
		assertEquals(pieces.length, body.split("\n", -1).length, body);
		// A newline inside one piece never splits the request.
		assertEquals("a b\nc", ChatTranslate.payload(new String[] {"a\nb", "c"}));
		// Rewriting keeps the lines and does not throw.
		String out = join(ChatTranslate.rewrite(runs(text, "gold"), text, new String[] {"Event in 5 min", "Join: /event"},
				ChatTranslate.MODE_REPLACE));
		assertTrue(out.contains("Event in 5 min") && out.contains("Join: /event"), out);
		out = join(ChatTranslate.rewrite(runs(text, "gold"), text, new String[] {"Event in 5 min", "Join: /event"},
				ChatTranslate.MODE_BELOW));
		assertTrue(out.contains("Event starts in five minutes") && out.contains("Event in 5 min"), out);
		// A player message with a line break in it.
		ChatCopy.Data chat = new ChatCopy.Data("<Steve> hola\namigos", false);
		ChatTranslate.index(runs(chat.text, "chat"), chat);
		assertEquals("hola amigos", ChatTranslate.payload(chat.translationPieces));
		for (boolean on : new boolean[] {true, false}) {
			assertTrue(ChatTranslate.eligible("<Steve> hola\namigos", null, "Alex", on));
		}
	}

	@Test
	void sourceWithoutSenderIsAServerLine() {
		ChatTranslate.Source blank = new ChatTranslate.Source("", 0, 5);
		ChatTranslate.Source spaces = new ChatTranslate.Source("§7  ", 0, 5);
		assertTrue(ChatTranslate.eligible("Server restarting", blank, "Alex", true));
		assertTrue(ChatTranslate.eligible("Server restarting", spaces, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("Server restarting", blank, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("Server restarting", spaces, "Alex", false));
		assertEquals(false, ChatTranslate.eligible("Server restarting", blank, "", false));
		assertEquals(false, ChatTranslate.eligible("hola", ChatTranslate.Source.OUTGOING, "Alex", true));
		assertEquals(false, ChatTranslate.eligible("hola", ChatTranslate.Source.OUTGOING, "Alex", false));
		assertTrue(ChatTranslate.eligible("<Steve> hola", new ChatTranslate.Source("Steve", 8, 12), "Alex", false));
	}

	@Test
	void serverTextWithOurNameInThePrefixStillGetsAButton() {
		for (String line : new String[] {"Welcome Alex: enjoy your stay", "Welcome back Alex > have fun",
				"Hello Alex: rules below"}) {
			assertTrue(ChatTranslate.eligible(line, null, "Alex", true), line);
		}
		for (String line : new String[] {"<Alex> hola", "[VIP] Alex: hola", "Alex: hola", "Alex » hola", "From Alex: hola",
				"Alex whispers: hola", "[Alex -> Steve] hola", "[Guild] [MVP+] alex: hola", "To Steve: hola"}) {
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", true), line);
			assertEquals(false, ChatTranslate.eligible(line, null, "Alex", false), line);
		}
		// Off keeps the old behaviour: the name anywhere in the matched prefix counts as own.
		assertEquals(false, ChatTranslate.eligible("Welcome Alex: enjoy", null, "Alex", false));
		assertTrue(ChatTranslate.eligible("Welcome Steve: enjoy", null, "Alex", true));
	}

	@Test
	void applyRechecksEligibilityForLinesWithoutSource() throws Exception {
		java.lang.reflect.Field field = com.arcticlauncher.client.ArcticClient.class.getDeclaredField("config");
		field.setAccessible(true);
		Object previous = field.get(null);
		com.arcticlauncher.client.config.ClientConfig config = new com.arcticlauncher.client.config.ClientConfig();
		field.set(null, config);
		try {
			ChatTranslate.useService((body, target) -> new TranslationService.Result("Server restarting soon", "es"));
			String line = "Servidor reiniciando pronto";
			ChatCopy.Data data = new ChatCopy.Data(line, false);
			ChatTranslate.index(runs(line, "s"), data);
			ChatTranslate.toggle(data);
			waitFor(() -> ChatTranslate.entry(data).state == ChatTranslate.State.DONE);
			config.chatTranslateServerMessages = true;
			assertNotNull(ChatTranslate.apply(runs(line, "s"), data));
			config.chatTranslateServerMessages = false;
			assertNull(ChatTranslate.apply(runs(line, "s"), data));
		} finally {
			field.set(null, previous);
		}
	}

	@Test
	void rateLimitBacksOffWithoutHammering() throws Exception {
		ChatCopy.Data first = new ChatCopy.Data("Guten Morgen", false);
		ChatCopy.Data second = new ChatCopy.Data("Guten Abend", false);
		com.arcticlauncher.client.Lang.init(null, "en");
		final AtomicInteger calls = new AtomicInteger();
		ChatTranslate.useService((text, target) -> {
			calls.incrementAndGet();
			throw new TranslationService.RateLimited("HTTP 429", 30);
		});
		ChatTranslate.toggle(first);
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.FAILED);
		assertEquals("Translation limit reached. Try again later.", ChatTranslate.entry(first).error);
		// Clicks during the pause (this message or another) never reach the service.
		ChatTranslate.toggle(first);
		ChatTranslate.toggle(second);
		assertEquals(ChatTranslate.State.FAILED, ChatTranslate.entry(second).state);
		assertEquals(1, calls.get());
	}

	@Test
	void googleMakesOneRequestAndKeepsRetryAfter() throws Exception {
		final AtomicInteger hits = new AtomicInteger();
		HttpServer server = serve(x -> {
			hits.incrementAndGet();
			x.getResponseHeaders().add("Retry-After", "9");
			reply(x, 429, "no");
		});
		try {
			TranslationService g = new TranslationService.Google("http://127.0.0.1:" + server.getAddress().getPort() + "/t");
			TranslationService.RateLimited e = assertThrows(TranslationService.RateLimited.class, () -> g.translate("hallo", "en"));
			assertEquals(9, e.retryAfterSec);
			assertEquals(1, hits.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	void sameLanguageIsNotReplaced() throws Exception {
		ChatCopy.Data first = new ChatCopy.Data("hello there", false);
		ChatTranslate.useService((text, target) -> new TranslationService.Result(text, "en"));
		ChatTranslate.toggle(first);
		waitFor(() -> ChatTranslate.entry(first).state == ChatTranslate.State.SAME);
	}

	@Test
	void changedAnswerWorksWithUnknownOrMisidentifiedSource() throws Exception {
		for (String source : new String[] {"", "en"}) {
			String line = "<Steve> hola " + source;
			ChatTranslate.useService((text, target) -> new TranslationService.Result("hello", source));
			ChatCopy.Data data = new ChatCopy.Data(line, false);
			ChatTranslate.toggle(data);
			waitFor(() -> ChatTranslate.entry(data).state == ChatTranslate.State.DONE);
		}
	}

	private static ChatTranslate.Run<String> run(String text, String style, boolean keep, int color) {
		return new ChatTranslate.Run<String>(text, style, keep, color);
	}

	@Test
	void namesRanksAndClickablesStayWhenOnlyTheMessageIsTranslated() {
		// "[MVP+] Steve" in colour, ": " white, the message gray with a clickable item in the middle.
		List<ChatTranslate.Run<String>> in = new ArrayList<ChatTranslate.Run<String>>();
		in.add(run("[MVP+] ", "rank", false, 0x55FFFF));
		in.add(run("Steve", "name", true, 0x55FF55));
		in.add(run(": ", "colon", false, 0xFFFFFF));
		in.add(run("ich habe ", "msg", false, 0xAAAAAA));
		in.add(run("[Diamond Sword]", "item", true, 0xFFFF55));
		in.add(run(" gefunden", "msg", false, 0xAAAAAA));
		String text = "[MVP+] Steve: ich habe [Diamond Sword] gefunden";
		// Only the two plain spans are language.
		ChatTranslate.index(in, new ChatCopy.Data(text, false));
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, text, new String[] {"I found", "'s"}, ChatTranslate.MODE_REPLACE);
		assertEquals("[rank][MVP+] [name]Steve[colon]: [msg]I found[msg] [item][Diamond Sword][msg] [msg]'s", join(out));
	}

	@Test
	void anUnknownColouredHeaderIsKept() {
		// No sender pattern fits "Admin | Steve", but the coloured pieces are not plain text.
		List<ChatTranslate.Run<String>> in = new ArrayList<ChatTranslate.Run<String>>();
		in.add(run("Admin | Steve ", "name", false, 0xFF5555));
		in.add(run("hola a todos", "msg", false, 0xFFFFFF));
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, "Admin | Steve hola a todos", "hello all", ChatTranslate.MODE_REPLACE);
		assertEquals("[name]Admin | Steve [msg]hello all", join(out));
	}

	@Test
	void aWhollyColouredAnnouncementIsTranslated() {
		List<ChatTranslate.Run<String>> in = new ArrayList<ChatTranslate.Run<String>>();
		in.add(run("Server restart in 5 minutes", "msg", false, 0xFFFF55));
		List<ChatTranslate.Run<String>> out = ChatTranslate.rewrite(in, "Server restart in 5 minutes", "Neustart in 5 Minuten", ChatTranslate.MODE_REPLACE);
		assertEquals("[msg]Neustart in 5 Minuten", join(out));
	}

	@Test
	void piecesAreSentOnePerLineAndComeBackSplit() throws Exception {
		final AtomicReference<String> sent = new AtomicReference<String>();
		ChatTranslate.useService((text, target) -> {
			sent.set(text);
			return new TranslationService.Result("A\nB", "de");
		});
		List<ChatTranslate.Run<String>> in = new ArrayList<ChatTranslate.Run<String>>();
		in.add(run("ich habe ", "msg", false, -1));
		in.add(run("Steve", "name", true, -1));
		in.add(run(" gefunden", "msg", false, -1));
		String text = "ich habe Steve gefunden";
		ChatCopy.Data data = new ChatCopy.Data(text, false);
		ChatTranslate.index(in, data);
		ChatTranslate.toggle(data);
		waitFor(() -> ChatTranslate.entry(data).state == ChatTranslate.State.DONE);
		assertEquals("ich habe\ngefunden", sent.get());
		assertEquals(2, ChatTranslate.entry(data).parts.length);
	}

	@Test
	void legacyColourNames() {
		assertEquals(0x55FF55, ChatTranslate.legacyColor("§a"));
		assertEquals(-1, ChatTranslate.legacyColor("§l"));
		assertEquals(-1, ChatTranslate.legacyColor(null));
	}

	private static void waitFor(java.util.function.BooleanSupplier ok) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (!ok.getAsBoolean()) {
			if (System.currentTimeMillis() > end) throw new AssertionError("timed out");
			Thread.sleep(10);
		}
	}
}
