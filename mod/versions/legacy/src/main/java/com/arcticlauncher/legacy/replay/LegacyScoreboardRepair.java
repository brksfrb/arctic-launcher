package com.arcticlauncher.legacy.replay;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.Packet;
import net.minecraft.network.packet.s2c.play.ScoreboardObjectiveUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ScoreboardPlayerUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.TeamS2CPacket;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardCriterion;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.scoreboard.Team;

/**
 * Scoreboard packets in a replay can name an objective or team the recording never created:
 * a clip started in the world (before 1.8 snapshots carried the scoreboard), or a jump that
 * rebuilt the world. The game's handlers then throw (a null objective or team, or "player is
 * on another team"), the packet is lost and the next update fails the same way. This creates
 * what's missing first, as an empty objective or team that the packet then fills in, and leaves
 * out removals of things that are already gone.
 */
final class LegacyScoreboardRepair {
	private LegacyScoreboardRepair() {}

	/** Objective and team modes. */
	static final int ADD = 0;
	static final int REMOVE = 1;
	static final int UPDATE = 2;
	static final int JOIN = 3;
	static final int LEAVE = 4;
	/** Score update type: set (the other one removes). */
	private static final String SCORE_CHANGE = "CHANGE"; // i18n-ignore: an enum constant name

	/** Get the scoreboard ready for {@code packet}; false: leave the packet out. */
	@SuppressWarnings("rawtypes")
	static boolean prepare(Scoreboard board, Packet packet) {
		if (board == null) {
			return !(packet instanceof ScoreboardObjectiveUpdateS2CPacket || packet instanceof TeamS2CPacket
					|| packet instanceof ScoreboardPlayerUpdateS2CPacket);
		}
		if (packet instanceof ScoreboardObjectiveUpdateS2CPacket) {
			ScoreboardObjectiveUpdateS2CPacket p = (ScoreboardObjectiveUpdateS2CPacket) packet;
			return objective(board, p.getName(), p.getMode());
		}
		if (packet instanceof TeamS2CPacket) {
			TeamS2CPacket p = (TeamS2CPacket) packet;
			return team(board, p.getTeamName(), p.getMode(), p.getPlayerList());
		}
		if (packet instanceof ScoreboardPlayerUpdateS2CPacket) {
			ScoreboardPlayerUpdateS2CPacket p = (ScoreboardPlayerUpdateS2CPacket) packet;
			//#if MC >= 1.8
			boolean change = SCORE_CHANGE.equals(p.getType().name());
			//#else
			// 1.7.10 numbers it: 0 sets the score, 1 removes the player's scores.
			boolean change = p.method_7897() == 0;
			//#endif
			if (change) {
				// A score for an objective that isn't there would hang on a null objective.
				ensureObjective(board, p.getObjectiveName());
				// Still missing (an empty name, or one over 16 characters that the game refuses to
				// create): the handler would throw on the null objective and the replay would
				// stop on it, so the score is left out instead.
				return board.getNullableObjective(p.getObjectiveName()) != null;
			}
		}
		return true;
	}

	static boolean objective(Scoreboard board, String name, int mode) {
		ScoreboardObjective existing = board.getNullableObjective(name);
		switch (mode) {
			case ADD:
				if (existing != null) {
					// Created twice (a snapshot and the server both did): start it over like the server.
					board.removeObjective(existing);
				}
				return true;
			case REMOVE:
				return existing != null;
			case UPDATE:
				ensureObjective(board, name);
				return true;
			default:
				return true;
		}
	}

	private static void ensureObjective(Scoreboard board, String name) {
		if (name != null && !name.isEmpty() && name.length() <= 16 && board.getNullableObjective(name) == null) {
			board.method_4884(name, ScoreboardCriterion.DUMMY);
		}
	}

	static boolean team(Scoreboard board, String name, int mode, java.util.Collection<String> players) {
		Team existing = board.getTeam(name);
		switch (mode) {
			case ADD:
				if (existing != null) {
					board.removeTeam(existing);
				}
				return true;
			case REMOVE:
				return existing != null;
			case UPDATE:
			case JOIN:
				if (existing == null && name != null && name.length() <= 16) {
					board.addTeam(name);
				}
				// A name the game refuses (over 16 characters) leaves no team: the handler would
				// throw on it, so the packet is left out.
				return board.getTeam(name) != null;
			case LEAVE:
				if (existing == null) {
					return false;
				}
				// The game stops at the first player who isn't on this team; take off only those who are.
				List<String> leaving = new ArrayList<String>(players);
				for (String player : leaving) {
					if (board.getPlayerTeam(player) == existing) {
						board.removePlayerFromTeam(player, existing);
					}
				}
				// Already done by hand above, so the game's handler never runs: it would throw
				// ("player is not on this team") at the first player who isn't on it and stop the
				// replay. Nothing else in a LEAVE packet changes the scoreboard.
				return false;
			default:
				return true;
		}
	}
}
