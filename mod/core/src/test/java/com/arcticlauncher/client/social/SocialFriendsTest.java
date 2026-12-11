package com.arcticlauncher.client.social;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which friend a player in the world is (the player menu's Add friend or Remove friend). */
class SocialFriendsTest {
	private static Social.Friend friend(String json) {
		return new Social.Friend(new Gson().fromJson(json, JsonObject.class));
	}

	@Test
	void aFriendIsFoundByAMinecraftNameTheyPlayAs() {
		List<Social.Friend> friends = new ArrayList<Social.Friend>();
		friends.add(friend("{\"id\":\"p1\",\"name\":\"Burak\",\"accounts\":[{\"uuid\":\"u1\",\"name\":\"Steve\"},{\"uuid\":\"u2\",\"name\":\"Alt_2\"}]}"));
		friends.add(friend("{\"id\":\"p2\",\"name\":\"Alex\"}"));
		assertEquals("p1", Social.friendNamed(friends, "steve").id);
		assertEquals("p1", Social.friendNamed(friends, "Alt_2").id);
		// Friends who keep their accounts to themselves are still known by their Arctic name.
		assertEquals("p2", Social.friendNamed(friends, "ALEX").id);
		assertNull(Social.friendNamed(friends, "Steven"));
		assertNull(Social.friendNamed(friends, ""));
		assertNull(Social.friendNamed(friends, null));
	}

	@Test
	void anAccountNameWinsOverAnotherFriendsArcticName() {
		List<Social.Friend> friends = new ArrayList<Social.Friend>();
		friends.add(friend("{\"id\":\"p1\",\"name\":\"Steve\"}"));
		friends.add(friend("{\"id\":\"p2\",\"name\":\"Sam\",\"accounts\":[{\"uuid\":\"u\",\"name\":\"Steve\"}]}"));
		assertEquals("p2", Social.friendNamed(friends, "Steve").id);
	}
}
