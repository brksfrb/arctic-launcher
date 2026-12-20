package com.arcticlauncher.legacy;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.Window;
import net.minecraft.entity.Entity;
import net.minecraft.item.Item;
import net.minecraft.util.Identifier;

/**
 * The few calls that differ between 1.7.10 and 1.8+ in a way one method can hide, so the shared
 * sources stay free of version blocks for them. On 1.8+ each is exactly the call it replaces.
 */
public final class LegacyCompat {
	private LegacyCompat() {
	}

	/** The scaled window size as the GUI sees it now. */
	public static Window window(MinecraftClient mc) {
		//#if MC >= 1.8
		return new Window(mc);
		//#else
		return new Window(mc, mc.width, mc.height);
		//#endif
	}

	/** An item's registry name ("minecraft:bow"), or null. */
	public static Identifier itemId(Item item) {
		//#if MC >= 1.8
		return (Identifier) Item.REGISTRY.getIdentifier(item);
		//#else
		// 1.7.10's registry is keyed by the name as a string.
		String name = Item.REGISTRY.getId(item);
		return name == null ? null : new Identifier(name);
		//#endif
	}

	/** The item registered under a name ("bow" or "minecraft:bow"), or null. */
	public static Item item(String name) {
		//#if MC >= 1.8
		return (Item) Item.REGISTRY.get(new Identifier(name));
		//#else
		return (Item) Item.REGISTRY.get(new Identifier(name).toString());
		//#endif
	}

	/** The frames per second the game counted over the last second. */
	public static int fps() {
		//#if MC >= 1.8
		return MinecraftClient.getCurrentFps();
		//#else
		// 1.7.10 keeps the count private; its debug line starts with it ("60 fps, 3 chunk updates").
		String line = MinecraftClient.getInstance().fpsDebugString;
		int end = line == null ? -1 : line.indexOf(' ');
		try {
			return end > 0 ? Integer.parseInt(line.substring(0, end)) : 0;
		} catch (NumberFormatException e) {
			return 0;
		}
		//#endif
	}

	/** The block an entity stands in: {x, y, z}. */
	public static int[] blockPos(Entity e) {
		//#if MC >= 1.8
		net.minecraft.util.math.BlockPos pos = e.getBlockPos();
		return new int[] {pos.getX(), pos.getY(), pos.getZ()};
		//#else
		return new int[] {net.minecraft.util.math.MathHelper.floor(e.x), net.minecraft.util.math.MathHelper.floor(e.y),
				net.minecraft.util.math.MathHelper.floor(e.z)};
		//#endif
	}

	/** The color and style codes in force at the end of a text ("§c§l"), as the game's font works them out. */
	public static String formattingOnly(String text) {
		//#if MC >= 1.8
		return net.minecraft.client.font.TextRenderer.getFormattingOnly(text);
		//#else
		// 1.7.10's is private; this is the same rule: a color starts afresh, a style adds on.
		String codes = "";
		for (int i = text.indexOf('\u00a7'); i >= 0 && i < text.length() - 1; i = text.indexOf('\u00a7', i + 1)) {
			char c = Character.toLowerCase(text.charAt(i + 1));
			if (c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
				codes = "\u00a7" + c;
			} else if (c >= 'k' && c <= 'o' || c == 'r') {
				codes = codes + "\u00a7" + text.charAt(i + 1);
			}
		}
		return codes;
		//#endif
	}

	/** A chat line's text as the chat draws it: without its color codes when chat colors are off. */
	public static String renderChatText(String text, boolean colors) {
		//#if MC >= 1.8
		return net.minecraft.client.util.Texts.getRenderChatMessage(text, colors);
		//#else
		return !colors && !MinecraftClient.getInstance().options.chatColor ? net.minecraft.util.Formatting.strip(text) : text;
		//#endif
	}
}
