package com.arcticlauncher.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;

import com.arcticlauncher.client.Lang;
/** What the extra HUD widgets read: light, items, food, the resource pack. */
final class WorldStats {
	private WorldStats() {}

	static int[] light() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			return null;
		}
		BlockPos pos = Compat.blockPos(p);
		//#if MC >= 1.14
		return new int[] {mc.level.getBrightness(LightLayer.BLOCK, pos), mc.level.getBrightness(LightLayer.SKY, pos)};
		//#else
		return new int[] {mc.level.getLuminance(LightLayer.BLOCK, pos), mc.level.getLuminance(LightLayer.SKY, pos)};
		//#endif
	}

	/** The registry name of the item in the main or off hand, or null for none. */
	static String heldItemName(boolean offHand) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return null;
		}
		ItemStack stack = offHand ? p.getOffhandItem() : p.getMainHandItem();
		return stack.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
	}

	/** The slots of a container item (shulker box, chest...: null for empty ones), or null for any other item or an empty one. */
	static Object[] peek(Object stackObject) {
		ItemStack stack = (ItemStack) stackObject;
		if (stack.isEmpty()) {
			return null;
		}
		int size = com.arcticlauncher.client.feature.ContainerPeek.slotsFor(BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath());
		net.minecraft.core.NonNullList<ItemStack> items = net.minecraft.core.NonNullList.withSize(27, ItemStack.EMPTY);
		//#if MC >= 1.20.5
		net.minecraft.world.item.component.ItemContainerContents contents = stack.get(net.minecraft.core.component.DataComponents.CONTAINER);
		if (contents == null) {
			return null;
		}
		contents.copyInto(items);
		//#else
		net.minecraft.nbt.CompoundTag tag = stack.getTagElement("BlockEntityTag"); // i18n-ignore
		if (tag == null || !tag.contains("Items", 9)) {
			return null;
		}
		net.minecraft.world.ContainerHelper.loadAllItems(tag, items);
		//#endif
		Object[] out = new Object[size];
		boolean any = false;
		for (int i = 0; i < size; i++) {
			if (!items.get(i).isEmpty()) {
				out[i] = items.get(i);
				any = true;
			}
		}
		return any ? out : null;
	}

	/** The colour a shulker box item gives Shulker Peek's window (0 for other items). */
	static int peekTint(Object stackObject) {
		ItemStack stack = (ItemStack) stackObject;
		return stack.isEmpty() ? 0 : com.arcticlauncher.client.feature.ContainerPeek.tintFor(BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath());
	}

	static int countItems(String idPart) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return -1;
		}
		Inventory inventory = Compat.inventory(p);
		int n = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().contains(idPart)) {
				n += stack.getCount();
			}
		}
		return n;
	}

	/** What is left of the cooldown of a carried item (0 to 1), or -1 when you don't carry it. */
	static float cooldown(String idPart) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return -1f;
		}
		Inventory inventory = Compat.inventory(p);
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().contains(idPart)) {
				//#if MC >= 1.21.2
				return p.getCooldowns().getCooldownPercent(stack, 0f);
				//#else
				return p.getCooldowns().getCooldownPercent(stack.getItem(), 0f);
				//#endif
			}
		}
		return -1f;
	}

	/** Arrows by kind (their name tells tipped kinds apart): {stack, count}. */
	static java.util.List<Object[]> arrows() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return java.util.Collections.emptyList();
		}
		Inventory inventory = Compat.inventory(p);
		java.util.Map<String, Object[]> kinds = new java.util.LinkedHashMap<String, Object[]>();
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			if (stack.isEmpty() || !BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("arrow")) {
				continue;
			}
			String kind = stack.getHoverName().getString();
			Object[] row = kinds.get(kind);
			if (row == null) {
				kinds.put(kind, new Object[] {stack, stack.getCount()});
			} else {
				row[1] = (Integer) row[1] + stack.getCount();
			}
		}
		return new java.util.ArrayList<Object[]>(kinds.values());
	}

	/** The game draws the hunger bar: survival or adventure, and not riding a mount (which shows its health instead). */
	static boolean hungerBarShown() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p != null && !p.isCreative() && !p.isSpectator() && !(p.getVehicle() instanceof net.minecraft.world.entity.LivingEntity);
	}

	/** See Platform.mountedBars: {mount max health, jump bar 0/1, your max health plus absorption, your armor}, or null. */
	static float[] mountedBars() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null || p.isCreative() || p.isSpectator() || !(p.getVehicle() instanceof net.minecraft.world.entity.LivingEntity)) {
			return null;
		}
		net.minecraft.world.entity.LivingEntity mount = (net.minecraft.world.entity.LivingEntity) p.getVehicle();
		// As the game lays out your hearts: the larger of max health and health, plus absorption rounded up.
		float health = Math.max(p.getMaxHealth(), (float) Math.ceil(p.getHealth())) + (float) Math.ceil(p.getAbsorptionAmount());
		return new float[] {mount.getMaxHealth(), HorseInfo.hasJumpBar(mount) ? 1f : 0f, health, p.getArmorValue()};
	}

	static float[] food() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return null;
		}
		return new float[] {p.getFoodData().getFoodLevel(), p.getFoodData().getSaturationLevel()};
	}

	/** The food in your hand as {hunger, saturation it adds}: from 1.20.5, where foods are item components. */
	static float[] heldFood() {
		//#if MC >= 1.20.5
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return null;
		}
		for (ItemStack stack : new ItemStack[] {p.getMainHandItem(), p.getOffhandItem()}) {
			net.minecraft.world.food.FoodProperties food = stack.isEmpty() ? null : stack.get(net.minecraft.core.component.DataComponents.FOOD);
			if (food != null) {
				float nutrition = food.nutrition();
				//#if MC >= 1.21.2
				float saturation = food.saturation();
				//#else
				// Before 1.21.2 the number is a modifier: saturation = hunger * modifier * 2.
				float saturation = nutrition * food.saturation() * 2f;
				//#endif
				return new float[] {nutrition, saturation};
			}
		}
		//#endif
		return null;
	}

	/** The highest resource pack you added (not the built-in ones). */
	static String resourcePack() {
		String top = null;
		for (net.minecraft.server.packs.repository.Pack pack : selectedPacks(Minecraft.getInstance().getResourcePackRepository())) {
			String id = pack.getId();
			if (id.startsWith("file/") || id.startsWith("server/") || id.startsWith("world/")) {
				top = pack.getTitle().getString();
			}
		}
		return top;
	}

	/** The server address, or "sp:" + the singleplayer world's name; null outside a world. */
	static String worldKey() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return null;
		}
		if (mc.getSingleplayerServer() != null) {
			//#if MC >= 1.16
			// The save's folder, not its name: several worlds can be called "New World", and a
			// death waypoint or marker of one must never show in another.
			java.nio.file.Path folder = mc.getSingleplayerServer()
					.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).normalize().getFileName();
			return "sp:" + (folder != null ? folder.toString() : mc.getSingleplayerServer().getWorldData().getLevelName());
			//#else
			return "sp:" + mc.getSingleplayerServer().getLevelName();
			//#endif
		}
		net.minecraft.client.multiplayer.ServerData server = mc.getCurrentServer();
		return server == null ? "unknown" : server.ip.toLowerCase(java.util.Locale.ROOT);
	}

	static String dimension() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			return "overworld";
		}
		//#if MC >= 1.21.11
		return mc.level.dimension().identifier().getPath();
		//#elif MC >= 1.16
		return mc.level.dimension().location().getPath();
		//#else
		//#if MC >= 1.14
		return net.minecraft.world.level.dimension.DimensionType.getName(mc.level.getDimension().getType()).getPath();
		//#else
		return net.minecraft.world.level.dimension.DimensionType.getName(mc.player.dimension).getPath();
		//#endif
		//#endif
	}

	/** Turn on a pack from the resource pack folder, on top of the others, and reload. */
	static void enablePack(String fileName) {
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.server.packs.repository.PackRepository repo = mc.getResourcePackRepository();
		repo.reload();
		String id = "file/" + fileName;
		if (!isAvailable(repo, id)) {
			ArcticMod.LOG.warn("pack {} isn't available after the download", id);
			return;
		}
		java.util.List<String> selected = selectedIds(repo);
		selected.remove(id);
		// Below Arctic's own packs (the smooth font), above everything else.
		int at = selected.size();
		while (at > 0 && selected.get(at - 1).startsWith("arctic")) {
			at--;
		}
		selected.add(at, id);
		select(repo, selected);
		applyPacks(mc, repo);
	}

	/** User-visible packs: on ones top first, then the rest by name. */
	static java.util.List<com.arcticlauncher.client.packs.PackInfo> packs(java.io.File folder) {
		net.minecraft.server.packs.repository.PackRepository repo = Minecraft.getInstance().getResourcePackRepository();
		repo.reload();
		java.util.List<String> selected = selectedIds(repo);
		java.util.List<com.arcticlauncher.client.packs.PackInfo> on = new java.util.ArrayList<>();
		java.util.List<com.arcticlauncher.client.packs.PackInfo> off = new java.util.ArrayList<>();
		for (net.minecraft.server.packs.repository.Pack p : availablePacks(repo)) {
			String id = p.getId();
			if (id.startsWith("arctic") || com.arcticlauncher.client.packs.PackVisibility.isHidden(p)) {
				continue;
			}
			java.io.File file = id.startsWith("file/") ? new java.io.File(folder, id.substring("file/".length())) : null;
			com.arcticlauncher.client.packs.PackInfo info = new com.arcticlauncher.client.packs.PackInfo(id, p.getTitle().getString(),
					p.getDescription().getString(), selected.contains(id), p.isRequired(), file);
			(info.enabled ? on : off).add(info);
		}
		// Selected ids go bottom to top; show the top first.
		on.sort(java.util.Comparator.comparingInt((com.arcticlauncher.client.packs.PackInfo i) -> -selected.indexOf(i.id)));
		off.sort(java.util.Comparator.comparing((com.arcticlauncher.client.packs.PackInfo i) -> i.title.toLowerCase(java.util.Locale.ROOT)));
		on.addAll(off);
		return on;
	}

	/** Exactly these packs on (top first), keeping required and Arctic's own ones. */
	static void setPacks(java.util.List<String> enabledTopFirst) {
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.server.packs.repository.PackRepository repo = mc.getResourcePackRepository();
		java.util.List<String> bottomFirst = new java.util.ArrayList<>();
		java.util.List<String> arctic = new java.util.ArrayList<>();
		for (String id : selectedIds(repo)) {
			net.minecraft.server.packs.repository.Pack p = repo.getPack(id);
			if (id.startsWith("arctic")) {
				arctic.add(id);
			} else if (p != null && (p.isRequired() || com.arcticlauncher.client.packs.PackVisibility.isHidden(p))
					&& !enabledTopFirst.contains(id)) {
				bottomFirst.add(id);
			}
		}
		for (int i = enabledTopFirst.size() - 1; i >= 0; i--) {
			String id = enabledTopFirst.get(i);
			if (isAvailable(repo, id) && !bottomFirst.contains(id)) {
				bottomFirst.add(id);
			}
		}
		bottomFirst.addAll(arctic);
		select(repo, bottomFirst);
		applyPacks(mc, repo);
	}

	/** Delete the saves whose folder names start with {@code prefix}. */
	static void deleteWorlds(java.io.File saves, String prefix) {
		java.io.File[] dirs = saves.listFiles();
		if (dirs == null) {
			return;
		}
		for (java.io.File dir : dirs) {
			if (!dir.isDirectory() || !dir.getName().startsWith(prefix)) {
				continue;
			}
			try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(dir.toPath())) {
				files.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
			} catch (java.io.IOException e) {
				ArcticMod.LOG.warn("couldn't delete {}: {}", dir.getName(), e.toString());
			}
		}
	}

	static boolean dead() {
		LocalPlayer p = Minecraft.getInstance().player;
		//#if MC >= 1.16
		return p != null && p.isDeadOrDying();
		//#else
		return p != null && p.getHealth() <= 0;
		//#endif
	}

	static void sendChat(String text) {
		Compat.sendChat(text);
	}

	/** Save the chosen packs to the options and reload. */
	private static void applyPacks(Minecraft mc, net.minecraft.server.packs.repository.PackRepository repo) {
		//#if MC >= 1.19.4
		mc.options.updateResourcePacks(repo);
		//#else
		mc.options.resourcePacks.clear();
		mc.options.incompatibleResourcePacks.clear();
		for (net.minecraft.server.packs.repository.Pack pack : selectedPacks(repo)) {
			if (!pack.isFixedPosition()) {
				mc.options.resourcePacks.add(pack.getId());
				if (!pack.getCompatibility().isCompatible()) {
					mc.options.incompatibleResourcePacks.add(pack.getId());
				}
			}
		}
		mc.options.save();
		//#if MC >= 1.14
		mc.reloadResourcePacks();
		//#else
		mc.reloadResources();
		//#endif
		//#endif
	}

	// ---- The pack repository (generic, without id lookups, before 1.16) ----------------

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static java.util.Collection<? extends net.minecraft.server.packs.repository.Pack> selectedPacks(
			net.minecraft.server.packs.repository.PackRepository repo) {
		//#if MC >= 1.16
		return repo.getSelectedPacks();
		//#else
		return repo.getSelected();
		//#endif
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static java.util.Collection<? extends net.minecraft.server.packs.repository.Pack> availablePacks(
			net.minecraft.server.packs.repository.PackRepository repo) {
		//#if MC >= 1.16
		return repo.getAvailablePacks();
		//#else
		return repo.getAvailable();
		//#endif
	}

	/** Selected pack ids, bottom first. */
	@SuppressWarnings("rawtypes")
	private static java.util.List<String> selectedIds(net.minecraft.server.packs.repository.PackRepository repo) {
		//#if MC >= 1.16
		return new java.util.ArrayList<>(repo.getSelectedIds());
		//#else
		java.util.List<String> ids = new java.util.ArrayList<>();
		for (net.minecraft.server.packs.repository.Pack p : selectedPacks(repo)) {
			ids.add(p.getId());
		}
		return ids;
		//#endif
	}

	@SuppressWarnings("rawtypes")
	private static boolean isAvailable(net.minecraft.server.packs.repository.PackRepository repo, String id) {
		//#if MC >= 1.16
		return repo.isAvailable(id);
		//#else
		return repo.getPack(id) != null;
		//#endif
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static void select(net.minecraft.server.packs.repository.PackRepository repo, java.util.List<String> ids) {
		//#if MC >= 1.16
		repo.setSelected(ids);
		//#else
		java.util.List packs = new java.util.ArrayList();
		for (String id : ids) {
			Object p = repo.getPack(id);
			if (p != null) {
				packs.add(p);
			}
		}
		repo.setSelected(packs);
		//#endif
	}
}
