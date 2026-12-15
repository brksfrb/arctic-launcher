package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.AutoReply;

class AutoRepliesAliasTest {
	private static AutoReply rule(String when, String say) {
		AutoReply r = new AutoReply();
		r.when = when;
		r.say = say;
		return r;
	}

	private static List<AutoReply> rules(AutoReply... r) {
		return new ArrayList<AutoReply>(java.util.Arrays.asList(r));
	}

	@Test
	void matchesWholeFirstWordCaseInsensitive() {
		List<AutoReply> r = rules(rule("/wami", "hello"));
		assertEquals("hello", AutoReplies.alias("/wami", r));
		assertEquals("hello", AutoReplies.alias("/WaMi", r));
		assertEquals("hello", AutoReplies.alias("/wami foo bar", r));
		assertNull(AutoReplies.alias("/wami2", r));
		assertNull(AutoReplies.alias("/wam", r));
		assertNull(AutoReplies.alias("wami", r));
	}

	@Test
	void fillsTrailingArgsByPosition() {
		List<AutoReply> r = rules(rule("/tpx", "/tp {1} {2} {3} | {args} | {4}"));
		assertEquals("/tp a b c | a b c | ", AutoReplies.alias("/tpx a b c", r));
		assertEquals("/tp a   | a | ", AutoReplies.alias("/tpx a", r));
	}

	@Test
	void chatTriggersAreNotAliases() {
		assertNull(AutoReplies.alias("/gg", rules(rule("gg", "x"))));
	}

	/** A platform that records what was sent (and runs the send hook again, as the game does). */
	private static final class Sent {
		final List<String> sent = new ArrayList<String>();
		List<AutoReply> aliasRules;
		final Platform platform = (Platform) java.lang.reflect.Proxy.newProxyInstance(Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class}, (proxy, m, args) -> {
					if (m.getName().equals("sendChat")) {
						sent.add((String) args[0]);
						AutoReplies.intercept((String) args[0], true, aliasRules, (Platform) proxy);
					} else if (m.getName().equals("position")) {
						return new double[] {1.5, 64, -3.2, 0};
					} else if (m.getName().equals("server")) {
						return "Singleplayer";
					} else if (m.getReturnType() == boolean.class) {
						return false;
					} else if (m.getReturnType().isPrimitive()) {
						return 0;
					}
					return null;
				});
	}

	@Test
	void interceptSendsAnswerOnceAsCommandOrChat() {
		List<AutoReply> r = rules(rule("/a", "/b {1}"), rule("/b", "/a loop"), rule("/c", "hi {x} {y} {z}"), rule("/d", ""));
		Sent p = new Sent();
		p.aliasRules = r;
		assertTrue(AutoReplies.intercept("/a x", true, r, p.platform));
		assertEquals(java.util.Arrays.asList("/b x"), p.sent);
		p.sent.clear();
		assertTrue(AutoReplies.intercept("/c", true, r, p.platform));
		assertEquals(java.util.Arrays.asList("hi 1 64 -4"), p.sent);
		p.sent.clear();
		assertTrue(AutoReplies.intercept("/d", true, r, p.platform));
		assertTrue(p.sent.isEmpty());
		assertFalse(AutoReplies.intercept("/zzz", true, r, p.platform));
		assertFalse(AutoReplies.intercept("/a", false, r, p.platform));
	}

	@Test
	void incomingMatchingIgnoresAliasRules() {
		AutoReplies a = new AutoReplies();
		Sent p = new Sent();
		a.onChat("someone typed /wami here", true, rules(rule("/wami", "no")));
		a.tick(p.platform);
		assertTrue(p.sent.isEmpty());
	}
}
