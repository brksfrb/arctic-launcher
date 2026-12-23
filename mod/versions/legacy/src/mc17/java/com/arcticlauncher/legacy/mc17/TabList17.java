package com.arcticlauncher.legacy.mc17;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.class_482;
import net.minecraft.client.network.ClientPlayNetworkHandler;

/**
 * 1.7.10's tab list: each row is only a name and a latency (no profile, no UUID; those came with 1.8's
 * PlayerListEntry).
 */
public final class TabList17 {
	private TabList17() {
	}

	private static List<class_482> rows() {
		ClientPlayNetworkHandler handler = MinecraftClient.getInstance().getNetworkHandler();
		List<class_482> out = new ArrayList<class_482>();
		if (handler == null || handler.field_7911 == null) {
			return out;
		}
		for (Object row : new ArrayList<Object>(handler.field_7911)) {
			if (row instanceof class_482) {
				out.add((class_482) row);
			}
		}
		return out;
	}

	/** The latency the server lists for this name (ms), or -1. */
	public static int latency(String name) {
		for (class_482 row : rows()) {
			if (row.field_1679.equals(name)) {
				return row.field_1680;
			}
		}
		return -1;
	}

	/** The names on the tab list, in its order. */
	public static List<String> names() {
		List<String> out = new ArrayList<String>();
		for (class_482 row : rows()) {
			out.add(row.field_1679);
		}
		return out;
	}
}
