package com.arcticlauncher.client.feature;

import java.io.File;
import java.util.Random;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * Coordinates custom visual death effects and custom {@code .mp3}/{@code .wav}/{@code .ogg} kill songs
 * when a target dies within the post-hit window.
 */
public final class KillEffects {
	public static final String[] EFFECTS = {
			"mods.kill_effect.off",
			"mods.kill_effect.lightning",
			"mods.kill_effect.confetti",
			"mods.kill_effect.blood",
			"mods.kill_effect.hearts",
			"mods.kill_effect.frost",
			"mods.kill_effect.flames"
	};

	public static final int[] COLORS = {
			0xFF5CE1E6,
			0xFFFFD84D,
			0xFFFF6767,
			0xFFA78BFA,
			0xFF86EFAC
	};

	public static final int[] SONG_DURATIONS = {3, 5, 8, 15, 30, 0};

	/** Built-in Combat Feedback kill sound volume preserved from pre-feature behavior. */
	static final float BUILTIN_KILL_SOUND_VOLUME = 0.8f;

	private static final Random RNG = new Random();

	private KillEffects() {}

	/** Fire built-in sound and, when target filter matches, custom kill song and visual death effect. */
	public static void triggerKill(ClientConfig c, Platform platform) {
		boolean customEligible = !c.killEffectPlayersOnly || platform.lastTargetIsPlayer();
		File track = customEligible ? KillAudio.resolveTrack(platform.killSoundsDir(), c.killSong, RNG) : null;
		if (track != null) {
			KillAudio.play(track, c.killSongVolume, c.killSongSeconds);
		} else if (c.killSound > 0) {
			platform.playSound(c.killSound, BUILTIN_KILL_SOUND_VOLUME);
		}
		if (customEligible && c.killEffect > 0) {
			double[] pos = platform.lastTargetDeathPos();
			if (pos != null && pos.length >= 3) {
				double h = pos.length >= 4 && pos[3] > 0 ? pos[3] : 1.8;
				platform.spawnKillEffect(c.killEffect, c.killEffectColor, clampIntensity(c.killEffectIntensity), pos[0], pos[1], pos[2], h);
			}
		}
	}

	/** Preview the chosen kill effect and sound/song at the player's current position. */
	public static void preview(ClientConfig c, Platform platform) {
		if (c == null || platform == null) {
			return;
		}
		File track = KillAudio.resolveTrack(platform.killSoundsDir(), c.killSong, RNG);
		if (track != null) {
			KillAudio.play(track, c.killSongVolume, c.killSongSeconds);
		} else {
			int soundKind = c.killSound > 0 ? c.killSound : 3;
			platform.playSound(soundKind, BUILTIN_KILL_SOUND_VOLUME);
		}
		if (c.killEffect > 0) {
			double[] pos = platform.position();
			if (pos != null && pos.length >= 3) {
				platform.spawnKillEffect(c.killEffect, c.killEffectColor, clampIntensity(c.killEffectIntensity), pos[0], pos[1], pos[2], 1.8);
			}
		}
	}

	private static int clampIntensity(int raw) {
		return raw <= 0 ? 100 : Math.max(50, Math.min(200, raw));
	}
}
