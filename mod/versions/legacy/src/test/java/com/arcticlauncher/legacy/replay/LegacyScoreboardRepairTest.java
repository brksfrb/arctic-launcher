package com.arcticlauncher.legacy.replay;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.network.Packet;
import net.minecraft.network.packet.s2c.play.ScoreboardObjectiveUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.TeamS2CPacket;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardCriterion;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.scoreboard.Team;
import org.junit.jupiter.api.Test;

/**
 * A clip started in the world on bedwarspractice.club only updated the objective
 * "fb-be4bf56" and team "fb-be4bf56:6" (mode 2); nothing created them, so the game's
 * handlers hit a null objective or team on every one of those packets.
 */
@SuppressWarnings("rawtypes")
class LegacyScoreboardRepairTest {
	private static ScoreboardObjective objective(String name) {
		return new Scoreboard().method_4884(name, ScoreboardCriterion.DUMMY);
	}

	private static Team team(String name, String... players) {
		Scoreboard source = new Scoreboard();
		Team team = source.addTeam(name);
		for (String p : players) source.addPlayerToTeam(p, name);
		return team;
	}

	/** A score being set. */
	private static Packet scoreUpdate(net.minecraft.scoreboard.ScoreboardPlayerScore score) {
		//#if MC >= 1.8
		return new net.minecraft.network.packet.s2c.play.ScoreboardPlayerUpdateS2CPacket(score);
		//#else
		return new net.minecraft.network.packet.s2c.play.ScoreboardPlayerUpdateS2CPacket(score, 0);
		//#endif
	}

	@Test void anUpdateForAnObjectiveNobodyCreatedCreatesItFirst() {
		Scoreboard board = new Scoreboard();
		Packet update = new ScoreboardObjectiveUpdateS2CPacket(objective("fb-be4bf56"), LegacyScoreboardRepair.UPDATE);
		assertTrue(LegacyScoreboardRepair.prepare(board, update));
		assertNotNull(board.getNullableObjective("fb-be4bf56"), "the handler sets its title next; it must exist");
		assertTrue(LegacyScoreboardRepair.prepare(board, update), "a second update leaves it alone");
		assertEquals(1, board.getObjectives().size());
	}

	@Test void removingAMissingObjectiveIsLeftOut() {
		Scoreboard board = new Scoreboard();
		assertFalse(LegacyScoreboardRepair.prepare(board, new ScoreboardObjectiveUpdateS2CPacket(objective("gone"), LegacyScoreboardRepair.REMOVE)));
	}

	@Test void creatingAnExistingObjectiveStartsItOver() {
		Scoreboard board = new Scoreboard();
		board.method_4884("dup", ScoreboardCriterion.DUMMY);
		assertTrue(LegacyScoreboardRepair.prepare(board, new ScoreboardObjectiveUpdateS2CPacket(objective("dup"), LegacyScoreboardRepair.ADD)));
		assertNull(board.getNullableObjective("dup"), "the handler creates it again without an 'already exists' error");
	}

	@Test void anUpdateOrJoinForATeamNobodyCreatedCreatesItFirst() {
		Scoreboard board = new Scoreboard();
		assertTrue(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(team("fb-be4bf56:6"), LegacyScoreboardRepair.UPDATE)));
		assertNotNull(board.getTeam("fb-be4bf56:6"));
		assertTrue(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(team("U-1"), Arrays.asList("Bot-9510"), LegacyScoreboardRepair.JOIN)));
		assertNotNull(board.getTeam("U-1"));
	}

	@Test void creatingAnExistingTeamStartsItOver() {
		Scoreboard board = new Scoreboard();
		board.addTeam("W-7");
		assertTrue(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(team("W-7", "Uniklops"), LegacyScoreboardRepair.ADD)));
		assertNull(board.getTeam("W-7"));
	}

	@Test void leavingRemovesOnlyPlayersOnThatTeam() {
		Scoreboard board = new Scoreboard();
		Team u0 = board.addTeam("U-0");
		board.addTeam("X-0");
		board.addPlayerToTeam("SnakeStripe", "U-0");
		board.addPlayerToTeam("Bot-1891", "X-0");
		// "Bot-1891" is on another team: the game would throw at it and keep SnakeStripe on U-0.
		Packet leave = new TeamS2CPacket(team("U-0"), Arrays.asList("Bot-1891", "SnakeStripe", "Nobody"), LegacyScoreboardRepair.LEAVE);
		assertFalse(LegacyScoreboardRepair.prepare(board, leave), "already applied here");
		assertNull(board.getPlayerTeam("SnakeStripe"));
		assertTrue(u0.getPlayerList().isEmpty());
		assertEquals("X-0", board.getPlayerTeam("Bot-1891").getName());
	}

	@Test void removingOrLeavingAMissingTeamIsLeftOut() {
		Scoreboard board = new Scoreboard();
		assertFalse(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(team("gone"), LegacyScoreboardRepair.REMOVE)));
		assertFalse(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(team("gone"), Arrays.asList("A"), LegacyScoreboardRepair.LEAVE)));
	}

	/**
	 * Names the game refuses to create (over 16 characters): nothing can be made for them, and the
	 * handler would throw on the null objective or team and stop the replay, so the packet is left out.
	 */
	@Test void aScoreOrTeamUpdateNamingSomethingTheGameCannotCreateIsLeftOut() {
		Scoreboard board = new Scoreboard();
		String tooLong = "objective-name-over-16";
		ScoreboardObjective missing = new ScoreboardObjective(new Scoreboard(), tooLong, ScoreboardCriterion.DUMMY);
		Packet score = scoreUpdate(new net.minecraft.scoreboard.ScoreboardPlayerScore(new Scoreboard(), missing, "Steve"));
		assertFalse(LegacyScoreboardRepair.prepare(board, score));
		assertNull(board.getNullableObjective(tooLong));
		Team longTeam = new Team(new Scoreboard(), "team-name-over-16-chars");
		assertFalse(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(longTeam, LegacyScoreboardRepair.UPDATE)));
		assertFalse(LegacyScoreboardRepair.prepare(board, new TeamS2CPacket(longTeam, Arrays.asList("A"), LegacyScoreboardRepair.JOIN)));
		assertTrue(board.getTeams().isEmpty());
		// A score for a missing objective that can be created still goes through, onto the new objective.
		Packet ok = scoreUpdate(new net.minecraft.scoreboard.ScoreboardPlayerScore(new Scoreboard(), objective("short"), "Steve"));
		assertTrue(LegacyScoreboardRepair.prepare(board, ok));
		assertNotNull(board.getNullableObjective("short"));
	}

	@Test void otherPacketsPassAndNoWorldMeansNoScoreboardPackets() {
		Scoreboard board = new Scoreboard();
		assertTrue(LegacyScoreboardRepair.prepare(board, new net.minecraft.network.packet.s2c.play.KeepAliveS2CPacket()));
		assertFalse(LegacyScoreboardRepair.prepare(null, new TeamS2CPacket(team("t"), LegacyScoreboardRepair.UPDATE)));
		assertTrue(LegacyScoreboardRepair.prepare(null, new net.minecraft.network.packet.s2c.play.KeepAliveS2CPacket()));
	}

	/** 1.7.10 and 1.8.9 write the scoreboard into a clip started in the world, so later updates find what they change. */
	@Test void theInWorldSnapshotCarriesTheScoreboard() throws Exception {
		java.lang.reflect.Method write;
		try {
			write = LegacyReplaySnapshot.class.getDeclaredMethod("scoreboard", Scoreboard.class, List.class);
		} catch (NoSuchMethodException e) {
			org.junit.jupiter.api.Assumptions.assumeTrue(false, "only 1.7.10 and 1.8 write a snapshot");
			return;
		}
		Scoreboard board = new Scoreboard();
		ScoreboardObjective side = board.method_4884("fb-be4bf56", ScoreboardCriterion.DUMMY);
		board.getPlayerScore("SnakeStripe", side).setScore(7);
		board.setObjectiveSlot(1, side);
		board.addTeam("fb-be4bf56:6");
		board.addPlayerToTeam("SnakeStripe", "fb-be4bf56:6");
		List<Packet> out = new ArrayList<Packet>();
		write.setAccessible(true);
		write.invoke(null, board, out);
		List<String> kinds = new ArrayList<String>();
		for (Packet p : out) kinds.add(p.getClass().getSimpleName());
		assertEquals(Arrays.asList("ScoreboardObjectiveUpdateS2CPacket", "ScoreboardPlayerUpdateS2CPacket",
				"ScoreboardDisplayS2CPacket", "TeamS2CPacket"), kinds);
		ScoreboardObjectiveUpdateS2CPacket created = (ScoreboardObjectiveUpdateS2CPacket) out.get(0);
		assertEquals(LegacyScoreboardRepair.ADD, created.getMode());
		TeamS2CPacket team = (TeamS2CPacket) out.get(3);
		assertEquals(LegacyScoreboardRepair.ADD, team.getMode());
		assertEquals(Arrays.asList("SnakeStripe"), new ArrayList<String>(team.getPlayerList()));
		//#if MC >= 1.8
		// What the recording stores and the viewer reads back. (Not on 1.7.10 here: its named jar puts
		// NetworkState's per-phase classes in another package, so that class only loads inside the game.)
		for (Packet p : out) {
			byte[] bytes = LegacyReplayCodec.encode(p);
			assertNotNull(bytes, p.getClass().getSimpleName());
			Packet back = LegacyReplayCodec.decode(net.minecraft.network.NetworkState.PLAY, java.nio.ByteBuffer.wrap(bytes));
			assertEquals(p.getClass(), back.getClass());
		}
		TeamS2CPacket teamBack = (TeamS2CPacket) LegacyReplayCodec.decode(net.minecraft.network.NetworkState.PLAY,
				java.nio.ByteBuffer.wrap(LegacyReplayCodec.encode(team)));
		assertEquals("fb-be4bf56:6", teamBack.getTeamName());
		assertEquals(Arrays.asList("SnakeStripe"), new ArrayList<String>(teamBack.getPlayerList()));
		//#endif
	}
}
