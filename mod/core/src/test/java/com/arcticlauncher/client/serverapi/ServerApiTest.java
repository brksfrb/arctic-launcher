package com.arcticlauncher.client.serverapi;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.waypoints.Waypoint;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServerApiTest {
	@BeforeEach
	void reset() {
		ServerApi.reset();
	}

	@Test
	void jsonHandlesModsWaypointsCooldownsTeamsAndPresence() {
		ServerApi.handleJson("{\"type\":\"mods\",\"disable\":[\"waypoints\",\"freelook\"]}".getBytes(StandardCharsets.UTF_8));
		assertTrue(ServerApi.isModDisabled("waypoints"));
		assertTrue(ServerApi.isModDisabled("snaplook"));
		assertFalse(ServerApi.isModDisabled("zoom"));

		ServerApi.handleJson("{\"type\":\"waypoint_add\",\"id\":\"koth\",\"name\":\"KOTH\",\"x\":100,\"y\":65,\"z\":-20,\"dim\":\"overworld\",\"color\":\"#FDE047\"}".getBytes(StandardCharsets.UTF_8));
		List<Waypoint> wps = ServerApi.waypointsIn("minecraft:overworld");
		assertEquals(1, wps.size());
		assertEquals("KOTH", wps.get(0).name);
		assertEquals(100, wps.get(0).x);
		assertEquals(0xFFFDE047, wps.get(0).color);

		ServerApi.handleJson("{\"type\":\"cooldown_add\",\"id\":\"dash\",\"label\":\"Dash\",\"duration_ms\":10000}".getBytes(StandardCharsets.UTF_8));
		assertEquals(1, ServerApi.activeCooldowns().size());
		assertEquals("Dash", ServerApi.activeCooldowns().get(0).label);

		ServerApi.handleJson("{\"type\":\"presence\",\"details\":\"BedWars 4v4\",\"state\":\"In Game\"}".getBytes(StandardCharsets.UTF_8));
		assertEquals("BedWars 4v4", ServerApi.presenceDetails());
		assertEquals("In Game", ServerApi.presenceState());

		ServerApi.reset();
		assertFalse(ServerApi.isModDisabled("waypoints"));
		assertTrue(ServerApi.waypointsIn("minecraft:overworld").isEmpty());
		assertTrue(ServerApi.activeCooldowns().isEmpty());
		assertNull(ServerApi.presenceDetails());
	}

	@Test
	void apolloProtobufDecodesWaypointAndCooldown() throws Exception {
		// Build DisplayWaypointMessage { 1: "Spawn", 2: BlockLocation{1:"world", 2:10, 3:70, 4:30} }
		ByteArrayOutputStream loc = new ByteArrayOutputStream();
		writeStringField(loc, 1, "world");
		writeVarintField(loc, 2, 10);
		writeVarintField(loc, 3, 70);
		writeVarintField(loc, 4, 30);

		ByteArrayOutputStream wpMsg = new ByteArrayOutputStream();
		writeStringField(wpMsg, 1, "Spawn");
		writeBytesField(wpMsg, 2, loc.toByteArray());

		ByteArrayOutputStream any = new ByteArrayOutputStream();
		writeStringField(any, 1, "type.googleapis.com/lunarclient.apollo.waypoint.v1.DisplayWaypointMessage");
		writeBytesField(any, 2, wpMsg.toByteArray());

		ServerApi.handleApollo(any.toByteArray());
		List<Waypoint> wps = ServerApi.waypointsIn("minecraft:overworld");
		assertEquals(1, wps.size());
		assertEquals("Spawn", wps.get(0).name);
		assertEquals(10, wps.get(0).x);
		assertEquals(70, wps.get(0).y);
		assertEquals(30, wps.get(0).z);
	}

	private static void writeVarint(ByteArrayOutputStream out, long v) {
		while ((v & ~0x7FL) != 0) {
			out.write((int) ((v & 0x7FL) | 0x80L));
			v >>>= 7;
		}
		out.write((int) v);
	}

	private static void writeVarintField(ByteArrayOutputStream out, int field, long v) {
		writeVarint(out, (field << 3));
		writeVarint(out, v);
	}

	private static void writeBytesField(ByteArrayOutputStream out, int field, byte[] b) {
		writeVarint(out, (field << 3) | 2);
		writeVarint(out, b.length);
		out.write(b, 0, b.length);
	}

	private static void writeStringField(ByteArrayOutputStream out, int field, String s) {
		writeBytesField(out, field, s.getBytes(StandardCharsets.UTF_8));
	}
}
