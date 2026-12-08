package com.arcticlauncher.client.feature;

import java.io.File;
import java.util.Random;

import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;

/**
 * Coordinates custom visual death effects and custom {@code .wav}/{@code .ogg} kill songs
 * when you kill a player or entity.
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

	private static final Random RNG = new Random();

	private KillEffects() {}

	/** Fire the configured kill sound/song and death effect at the killed target's position. */
	public static void triggerKill(ClientConfig c, Platform platform) {
		playConfiguredAudio(c, platform, false);
		if (c.killEffect > 0) {
			double[] pos = platform.lastTargetDeathPos();
			if (pos != null && pos.length >= 3) {
				double h = pos.length >= 4 && pos[3] > 0 ? pos[3] : 1.8;
				platform.spawnKillEffect(c.killEffect, c.killEffectColor, clampIntensity(c.killEffectIntensity), pos[0], pos[1], pos[2], h);
			}
		}
	}

	/** Preview the chosen kill effect & sound/song right in front of or at your current position. */
	public static void preview(ClientConfig c, Platform platform) {
		if (c == null || platform == null) {
			return;
		}
		playConfiguredAudio(c, platform, true);
		if (c.killEffect > 0) {
			double[] pos = platform.position();
			if (pos != null && pos.length >= 3) {
				platform.spawnKillEffect(c.killEffect, c.killEffectColor, clampIntensity(c.killEffectIntensity), pos[0], pos[1], pos[2], 1.8);
			}
		}
	}

	private static void playConfiguredAudio(ClientConfig c, Platform platform, boolean forPreview) {
		File track = KillAudio.resolveTrack(platform.killSoundsDir(), c.killSong, RNG);
		if (track != null) {
			KillAudio.play(track, c.killSongVolume, c.killSongSeconds);
			return;
		}
		int soundKind = c.killSound;
		if (forPreview && soundKind <= 0) {
			soundKind = 3;
		}
		if (soundKind > 0) {
			float vol = Math.max(0f, Math.min(1f, c.killSongVolume / 100f));
			platform.playSound(soundKind, vol);
		}
	}

	private static int clampIntensity(int raw) {
		return raw <= 0 ? 100 : Math.max(50, Math.min(200, raw));
	}
}
