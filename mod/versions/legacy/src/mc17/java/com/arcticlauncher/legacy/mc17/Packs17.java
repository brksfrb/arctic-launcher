package com.arcticlauncher.legacy.mc17;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import com.arcticlauncher.client.packs.PackInfo;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.class_1659;
import net.minecraft.client.resource.ResourcePackLoader;

/**
 * Resource packs on 1.7.10, whose pack entries are unnamed in Legacy Fabric's yarn (class_1659: method_5914 is the
 * file name, method_5915 the description) and which has no pack format to check.
 */
public final class Packs17 {
	private Packs17() {
	}

	private static List<class_1659> entries(List<?> raw) {
		List<class_1659> out = new ArrayList<class_1659>();
		for (Object o : raw) {
			out.add((class_1659) o);
		}
		return out;
	}

	/** The top enabled pack's name without ".zip", or null. */
	public static String top() {
		List<class_1659> selected = entries(MinecraftClient.getInstance().getResourcePackLoader().getSelectedResourcePacks());
		return selected.isEmpty() ? null : selected.get(selected.size() - 1).method_5914().replaceAll("\\.zip$", "");
	}

	public static void enable(String fileName) {
		ResourcePackLoader loader = MinecraftClient.getInstance().getResourcePackLoader();
		loader.initResourcePacks();
		for (class_1659 entry : entries(loader.getAvailableResourcePacks())) {
			if (entry.method_5914().equals(fileName)) {
				List<class_1659> selected = entries(loader.getSelectedResourcePacks());
				selected.remove(entry);
				selected.add(entry);
				apply(loader, selected);
				return;
			}
		}
	}

	/** Enabled packs top first, then the others by title. */
	public static List<PackInfo> list() {
		ResourcePackLoader loader = MinecraftClient.getInstance().getResourcePackLoader();
		loader.initResourcePacks();
		List<class_1659> selected = entries(loader.getSelectedResourcePacks());
		List<PackInfo> out = new ArrayList<PackInfo>();
		for (int i = selected.size() - 1; i >= 0; i--) {
			out.add(info(loader, selected.get(i), true));
		}
		List<PackInfo> off = new ArrayList<PackInfo>();
		for (class_1659 e : entries(loader.getAvailableResourcePacks())) {
			if (!selected.contains(e)) {
				off.add(info(loader, e, false));
			}
		}
		off.sort((a, b) -> a.title.compareToIgnoreCase(b.title));
		out.addAll(off);
		return out;
	}

	public static void set(List<String> enabledTopFirst) {
		ResourcePackLoader loader = MinecraftClient.getInstance().getResourcePackLoader();
		loader.initResourcePacks();
		List<class_1659> available = entries(loader.getAvailableResourcePacks());
		List<class_1659> bottomFirst = new ArrayList<class_1659>();
		for (int i = enabledTopFirst.size() - 1; i >= 0; i--) {
			for (class_1659 e : available) {
				if (e.method_5914().equals(enabledTopFirst.get(i))) {
					bottomFirst.add(e);
				}
			}
		}
		apply(loader, bottomFirst);
	}

	private static PackInfo info(ResourcePackLoader loader, class_1659 e, boolean on) {
		String name = e.method_5914();
		String title = name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip") ? name.substring(0, name.length() - 4) : name;
		return new PackInfo(name, title, e.method_5915(), on, false, new File(loader.getResourcePackDir(), name));
	}

	private static void apply(ResourcePackLoader loader, List<class_1659> bottomFirst) {
		MinecraftClient mc = MinecraftClient.getInstance();
		List<String> names = new ArrayList<String>();
		for (class_1659 e : bottomFirst) {
			names.add(e.method_5914());
		}
		loader.setSelectedResourcePacks(bottomFirst);
		mc.options.resourcePacks = names;
		mc.options.save();
		mc.reloadResources();
	}
}
