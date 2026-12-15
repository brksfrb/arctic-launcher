package com.arcticlauncher.client.config;

/** One of your own entries on the player menu: a name for the wheel and what it sends ("/msg {player} hi"). */
public final class PlayerAction {
	/** Shown on the wheel; empty shows the command itself. */
	public String label = "";
	/** A chat line or command; {player} becomes the name of the player the wheel opened for. */
	public String command = "";

	public PlayerAction() {}

	public PlayerAction(String label, String command) {
		this.label = label;
		this.command = command;
	}
}
