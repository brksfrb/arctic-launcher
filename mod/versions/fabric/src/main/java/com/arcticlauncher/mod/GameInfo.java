package com.arcticlauncher.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

/**
 * What the game HUD widgets read (armor, effects, held item, target).
 * Wired up where the game features are (see {@link Compat#FEATURES}).
 */
public final class GameInfo {
	private static final int TICKS_PER_SECOND = 20;
	// Long enough to bridge a missed aim mid-fight, short enough to go away
	// right after (it lingered 5 s).
	private static final long TARGET_MEMORY_MS = 1500;
	private static final String[] ROMAN = {"", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};

	private GameInfo() {}

	/** Preview stacks by item id, made once. */
	private static final Map<String, Object> SAMPLES = new HashMap<>();
	private static Object samplesLevel;

	private static Entity lastAttacked;
	private static long lastAttackTime;
	private static double lastAttackX;
	private static double lastAttackY;
	private static double lastAttackZ;
	private static double lastAttackHeight = 1.8;
	private static boolean lastAttackPlayer;

	private static LocalPlayer player() {
		return Minecraft.getInstance().player;
	}

	/** You hit {@code target}: remember it and report the reach. */
	public static double attacked(Entity target) {
		lastAttacked = target;
		lastAttackTime = System.currentTimeMillis();
		lastAttackPlayer = target instanceof net.minecraft.world.entity.player.Player;
		lastAttackX = Compat.x(target);
		lastAttackY = Compat.y(target);
		lastAttackZ = Compat.z(target);
		net.minecraft.world.phys.AABB box = target.getBoundingBox();
		lastAttackHeight = Math.max(0.5, box.maxY - box.minY);
		LocalPlayer p = player();
		if (p == null) {
			return -1;
		}
		// From the eyes to the nearest point of the target's box.
		net.minecraft.world.phys.Vec3 eye = p.getEyePosition(1f);
		double dx = Math.max(0, Math.max(box.minX - eye.x, eye.x - box.maxX));
		double dy = Math.max(0, Math.max(box.minY - eye.y, eye.y - box.maxY));
		double dz = Math.max(0, Math.max(box.minZ - eye.z, eye.z - box.maxZ));
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	public static int hurtTime() {
		LocalPlayer p = player();
		return p == null ? 0 : p.hurtTime;
	}

	public static List<Object[]> armor() {
		LocalPlayer p = player();
		if (p == null) {
			return Collections.emptyList();
		}
		List<Object[]> rows = new ArrayList<>();
		for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.MAINHAND}) {
			ItemStack stack = p.getItemBySlot(slot);
			if (!stack.isEmpty()) {
				String text = stack.isDamageableItem() ? String.valueOf(stack.getMaxDamage() - stack.getDamageValue()) : null;
				rows.add(new Object[] {stack, text});
			}
		}
		return rows;
	}

	/** {name, left, max, slot, tier} for worn and held items that wear out. */
	public static List<Object[]> durability() {
		LocalPlayer p = player();
		if (p == null) {
			return Collections.emptyList();
		}
		List<Object[]> rows = new ArrayList<>();
		for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET,
				EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND}) {
			ItemStack stack = p.getItemBySlot(slot);
			if (!stack.isEmpty() && stack.isDamageableItem()) {
				rows.add(new Object[] {stack.getHoverName().getString(), stack.getMaxDamage() - stack.getDamageValue(),
						stack.getMaxDamage(), slot.getName(),
						BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath()});
			}
		}
		return rows;
	}

	/** An item with this registry path exists (any time: the registry is there before a world). */
	public static boolean hasItem(String path) {
		Identifier id = Identifier.tryParse(path);
		//#if MC >= 1.14
		return id != null && BuiltInRegistries.ITEM.getOptional(id).isPresent();
		//#else
		return id != null && BuiltInRegistries.ITEM.containsKey(id);
		//#endif
	}

	/** Vanilla items that wear out, by registry path. Empty outside a world: item data isn't bound before it (see {@link #sampleItem}). */
	public static List<String> damageableItems() {
		if (Minecraft.getInstance().level == null) {
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<>();
		for (Object entry : BuiltInRegistries.ITEM) {
			net.minecraft.world.item.Item item = (net.minecraft.world.item.Item) entry;
			Identifier key = BuiltInRegistries.ITEM.getKey(item);
			if ("minecraft".equals(key.getNamespace()) && new ItemStack(item).isDamageableItem()) {
				out.add(key.getPath());
			}
		}
		Collections.sort(out);
		return out;
	}

	public static List<Object[]> effects() {
		LocalPlayer p = player();
		if (p == null) {
			return Collections.emptyList();
		}
		List<Object[]> rows = new ArrayList<>();
		for (MobEffectInstance e : p.getActiveEffects()) {
			//#if MC >= 1.20.6
			MobEffect effect = e.getEffect().value();
			//#else
			MobEffect effect = e.getEffect();
			//#endif
			int level = e.getAmplifier();
			String name = effect.getDisplayName().getString() + (level > 0 && level < ROMAN.length ? " " + ROMAN[level] : "");
			rows.add(new Object[] {name, time(e), effect.getColor(), sprite(e)});
		}
		return rows;
	}

	/** The mob effect's icon: an id into the GUI sprite atlas (1.21.6+) or a raw atlas sprite before that. */
	private static Object sprite(MobEffectInstance e) {
		//#if MC >= 1.21.6
		return Compat.mobEffectSprite(e.getEffect());
		//#elif MC >= 1.20.6
		return Minecraft.getInstance().getMobEffectTextures().get(e.getEffect());
		//#elif MC >= 1.14
		return Minecraft.getInstance().getMobEffectTextures().get(e.getEffect());
		//#else
		// 1.13 draws effect icons from the inventory texture; the HUD shows them as text.
		return null;
		//#endif
	}

	private static String time(MobEffectInstance e) {
		//#if MC >= 1.19.4
		if (e.isInfiniteDuration()) {
			return "∞";
		}
		//#endif
		int seconds = e.getDuration() / TICKS_PER_SECOND;
		return seconds / 60 + ":" + String.format("%02d", seconds % 60);
	}

	public static Object[] heldItem() {
		LocalPlayer p = player();
		if (p == null) {
			return null;
		}
		ItemStack held = p.getMainHandItem();
		if (held.isEmpty()) {
			return null;
		}
		Inventory inventory = Compat.inventory(p);
		int total = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack it = inventory.getItem(i);
			if (it.getItem() == held.getItem()) {
				total += it.getCount();
			}
		}
		return new Object[] {held, total};
	}

	/** Everything carried, one row per kind: {key, a copy of one stack, name, count}. */
	public static List<Object[]> carried() {
		LocalPlayer p = player();
		if (p == null) {
			return new ArrayList<>();
		}
		Inventory inventory = Compat.inventory(p);
		Map<String, Object[]> kinds = new LinkedHashMap<>();
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack it = inventory.getItem(i);
			if (it.isEmpty()) {
				continue;
			}
			String name = it.getHoverName().getString();
			String key = System.identityHashCode(it.getItem()) + ":" + name + (it.isEnchanted() ? "+" : "");
			Object[] row = kinds.get(key);
			if (row == null) {
				kinds.put(key, new Object[] {key, it.copy(), name, it.getCount()});
			} else {
				row[3] = (Integer) row[3] + it.getCount();
			}
		}
		return new ArrayList<>(kinds.values());
	}

	/** Null outside a world: item data isn't bound to the registries yet. */
	public static Object sampleItem(String id) {
		Object level = Minecraft.getInstance().level;
		if (level == null) {
			return null;
		}
		if (level != samplesLevel) {
			// A new world may bring new item data; don't reuse old stacks.
			SAMPLES.clear();
			samplesLevel = level;
		}
		//#if MC >= 1.14
		return SAMPLES.computeIfAbsent(id, k -> BuiltInRegistries.ITEM.getOptional(Identifier.tryParse(k)).map(ItemStack::new).orElse(null));
		//#else
		return SAMPLES.computeIfAbsent(id, k -> {
			Identifier parsed = Identifier.tryParse(k);
			return parsed != null && BuiltInRegistries.ITEM.containsKey(parsed) ? new ItemStack(BuiltInRegistries.ITEM.get(parsed)) : null;
		});
		//#endif
	}

	public static Object effectSprite(String id) {
		//#if MC >= 1.14
		return BuiltInRegistries.MOB_EFFECT.getOptional(Identifier.tryParse(id)).map(GameInfo::spriteFor).orElse(null);
		//#else
		Identifier parsed = Identifier.tryParse(id);
		if (parsed == null || !BuiltInRegistries.MOB_EFFECT.containsKey(parsed)) {
			return null;
		}
		MobEffect effect = BuiltInRegistries.MOB_EFFECT.get(parsed);
		return effect.getIconLevel() >= 0 ? Integer.valueOf(effect.getIconLevel()) : null;
		//#endif
	}

	private static Object spriteFor(MobEffect effect) {
		//#if MC >= 1.21.6
		return Compat.mobEffectSprite(BuiltInRegistries.MOB_EFFECT.wrapAsHolder(effect));
		//#elif MC >= 1.20.6
		return Minecraft.getInstance().getMobEffectTextures().get(BuiltInRegistries.MOB_EFFECT.wrapAsHolder(effect));
		//#elif MC >= 1.14
		return Minecraft.getInstance().getMobEffectTextures().get(effect);
		//#else
		return null;
		//#endif
	}

	/**
	 * Guard distance (16 blocks squared): minigame/PvP servers often teleport a killed player straight
	 * to spawn/lobby before removing the entity, so if it jumps &gt; 16 blocks on death we fall back
	 * to {@code lastAttackX/Y/Z} (updated every living tick).
	 */
	private static final double DEATH_TELEPORT_GUARD_SQ = 16.0 * 16.0;

	/** The creature you last hit is no longer alive (ignores chunk/dimension unloads on 1.17+). */
	public static boolean lastTargetDead() {
		Entity e = lastAttacked;
		if (!(e instanceof LivingEntity)) {
			return false;
		}
		if (e.isAlive()) {
			lastAttackX = Compat.x(e);
			lastAttackY = Compat.y(e);
			lastAttackZ = Compat.z(e);
			return false;
		}
		//#if MC >= 1.17
		Entity.RemovalReason reason = e.getRemovalReason();
		if (reason != null && !reason.shouldDestroy()) {
			lastAttacked = null;
			return false;
		}
		//#endif
		return true;
	}

	/** {health, hurtTime, burning} of the creature you last hit, or null; see Platform#lastTargetVitals. */
	public static float[] lastTargetVitals() {
		Entity e = lastAttacked;
		if (!(e instanceof LivingEntity)) {
			return null;
		}
		LivingEntity living = (LivingEntity) e;
		return new float[] {living.getHealth(), living.hurtTime, living.isOnFire() ? 1f : 0f};
	}

	public static boolean lastTargetIsPlayer() {
		return lastAttackPlayer;
	}

	public static double[] lastTargetDeathPos() {
		Entity e = lastAttacked;
		if (!(e instanceof LivingEntity)) {
			return null;
		}
		double x = Compat.x(e);
		double y = Compat.y(e);
		double z = Compat.z(e);
		double dx = x - lastAttackX;
		double dy = y - lastAttackY;
		double dz = z - lastAttackZ;
		if (dx * dx + dy * dy + dz * dz <= DEATH_TELEPORT_GUARD_SQ) {
			return new double[] {x, y, z, lastAttackHeight};
		}
		return new double[] {lastAttackX, lastAttackY, lastAttackZ, lastAttackHeight};
	}

	/** Your health and its maximum, in half hearts. */
	public static float[] health() {
		LocalPlayer p = player();
		return p == null ? null : new float[] {p.getHealth(), p.getMaxHealth()};
	}

	/** What you aim at, or what you hit in the last few seconds. */
	public static Object[] target() {
		Entity aimed = Minecraft.getInstance().crosshairPickEntity;
		Entity e = aimed instanceof LivingEntity ? aimed
				: System.currentTimeMillis() - lastAttackTime < TARGET_MEMORY_MS ? lastAttacked : null;
		if (!(e instanceof LivingEntity) || !((LivingEntity) e).isAlive()) {
			return null;
		}
		LivingEntity living = (LivingEntity) e;
		return new Object[] {living.getName().getString(), living.getHealth(), living.getMaxHealth()};
	}
}
