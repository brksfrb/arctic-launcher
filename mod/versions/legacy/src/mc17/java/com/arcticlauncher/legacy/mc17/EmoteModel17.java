package com.arcticlauncher.legacy.mc17;

/**
 * 1.7.10's player model is the plain biped model zombies and armor use too: PlayerModelEmoteMixin poses only
 * the one the player renderer marks, and moves what the hand holds with the forearm (1.8's setArmAngle).
 */
public interface EmoteModel17 {
	/** This is the player renderer's own model (emotes pose it). */
	void arctic$markPlayer();

	/** After the right arm's transform: on to the forearm when an emote bends it there. */
	void arctic$forearm(float scale);
}
