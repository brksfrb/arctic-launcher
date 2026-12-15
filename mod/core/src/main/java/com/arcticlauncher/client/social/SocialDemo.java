// i18n-ignore-file: made-up names for the screenshot self-test
package com.arcticlauncher.client.social;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.google.gson.JsonObject;

/**
 * Made-up friends for the Friends page's screenshot self-test
 * ({@code -Darctic.selftest=friends}): a mix of in game, online and offline,
 * requests both ways and a game invite. Nothing is sent anywhere.
 */
final class SocialDemo {
	private SocialDemo() {}

	private static int ticks;

	/** Opens the Friends page a moment after the title screen shows ({@code -Darctic.friendsdemo.view=all|requests|kit|more}). */
	static void tick() {
		if (++ticks != 60) {
			return;
		}
		String v = System.getProperty("arctic.friendsdemo.view", "online");
		com.arcticlauncher.client.menu.Menus.friendsDemo(v);
	}

	static void fill(Social social) {
		long now = System.currentTimeMillis();
		if ("empty".equals(System.getProperty("arctic.friendsdemo.view"))) {
			social.demoState(new ArrayList<JsonObject>());
			social.setFriends(new ArrayList<Social.Friend>(), new ArrayList<Social.Person>(), new ArrayList<Social.Person>());
			return;
		}
		List<Social.Friend> list = new ArrayList<Social.Friend>();
		list.add(new Social.Friend("p1", "Notch", true, true, "mc.hypixel.net", 2, true, "069a79f444e94726a5befca90e38aaf5"));
		list.add(new Social.Friend("p2", "jeb_", true, true, null, 0, true, "853c80ef3c3749fdaa49938b674adae6"));
		list.add(new Social.Friend("p3", "Dinnerbone", true, false, null, 0, true, "61699b2ed3274a019f1e0ea8c3f06bc6"));
		list.add(new Social.Friend("p4", "Grumm", true, false, null, 1, false, "e6b5c088068044df9e1b9bf11792291b"));
		list.add(new Social.Friend("p5", "FrostByte", false, false, null, 0, true, null));
		list.add(new Social.Friend("p6", "Snowdrift", false, false, null, 0, true, null));
		list.add(new Social.Friend("p7", "Polaris_", false, false, null, 0, true, null));
		list.add(new Social.Friend("p8", "IcicleKid", false, false, null, 0, true, null));
		list.add(new Social.Friend("p9", "Aurora", false, false, null, 0, true, null));
		list.add(new Social.Friend("p10", "Tundra", false, false, null, 0, true, null));
		list.get(4).lastSeen = now - 4 * 60_000L;
		list.get(5).lastSeen = now - 3 * 3_600_000L;
		list.get(6).lastSeen = now - 2 * 86_400_000L;
		list.get(7).lastSeen = now - 40 * 86_400_000L;
		List<Social.Person> in = Arrays.asList(new Social.Person("r1", "Glacier"), new Social.Person("r2", "BlizzardBee"));
		List<Social.Person> out = Arrays.asList(new Social.Person("r3", "Permafrost"));
		JsonObject inv = new JsonObject();
		inv.addProperty("id", "i1");
		inv.addProperty("kind", "server");
		inv.addProperty("target", "mc.hypixel.net");
		JsonObject from = new JsonObject();
		from.addProperty("id", "p1");
		from.addProperty("name", "Notch");
		inv.add("from", from);
		inv.addProperty("sent", now / 1000);
		social.demoState(Arrays.asList(inv));
		if ("chatlog".equals(System.getProperty("arctic.friendsdemo.view"))) {
			String shot = System.getProperty("arctic.friendsdemo.shot");
			String[][] lines = {
					{"p1", "hey, are you on?", "93600"},
					{"me", "yep, just got on", "93000"},
					{"p1", "we're doing bedwars on hypixel, 3 of us so far. come join when you can, I sent you an invite a minute ago", "400"},
					{"me", "nice, give me a sec", "380"},
					{"me", "what kit are you all using?", "300"},
					{"p1", "sword", "200"},
			};
			if (shot != null) {
				lines = new String[][] {
						{"p1", "hey, are you on?", "93600"},
						{"me", "yep, just got on", "93000"},
						{"p1", "", "200", shot},
						{"me", "nice!", "100"},
				};
			}
			social.demoChat("p1", lines);
		}
		// setFriends notes "last seen" for those online; the offline ones keep the made-up times.
		long[] keep = new long[list.size()];
		for (int i = 0; i < keep.length; i++) {
			keep[i] = list.get(i).lastSeen;
		}
		social.setFriends(list, in, out);
		for (int i = 0; i < keep.length; i++) {
			if (!list.get(i).online) {
				list.get(i).lastSeen = keep[i];
			}
		}
	}
}
