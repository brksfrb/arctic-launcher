package com.arcticlauncher.client.menu;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DurabilityWatch;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.ui.TextField;

/**
 * Low Durability's "Applies to": item type and material chips, or a searchable list of the items that wear out
 * (with a button for the one in hand). Types, materials and items the running version doesn't have aren't offered.
 */
final class DurabilityPicker {
	private static final int MAX_QUERY = 40;
	/** The search box is kept between rebuilds, so it keeps the keyboard while the list narrows. */
	private static TextField search;

	private DurabilityPicker() {}

	static void build(Host host, Form f, ClientConfig c, Platform p) {
		f.choice(Lang.t("mods.applies_to"), new String[] {Lang.t("mods.item_types"), Lang.t("mods.chosen_items")},
				() -> c.durabilityMode, mode -> c.durabilityMode = mode);
		if (c.durabilityMode == DurabilityWatch.MODE_ITEMS) {
			items(host, f, c, p);
		} else {
			types(f, c, p);
		}
	}

	/** The shown name of the item type {@code id}. */
	static String typeLabel(String id) {
		switch (id) {
			case "pickaxe": return Lang.t("mods.durability_type.pickaxe");
			case "axe": return Lang.t("mods.durability_type.axe");
			case "shovel": return Lang.t("mods.durability_type.shovel");
			case "hoe": return Lang.t("mods.durability_type.hoe");
			case "sword": return Lang.t("mods.durability_type.sword");
			case "bow": return Lang.t("mods.durability_type.bow");
			case "crossbow": return Lang.t("mods.durability_type.crossbow");
			case "trident": return Lang.t("mods.durability_type.trident");
			case "mace": return Lang.t("mods.durability_type.mace");
			case "fishing_rod": return Lang.t("mods.durability_type.fishing_rod");
			case "shears": return Lang.t("mods.durability_type.shears");
			case "flint_and_steel": return Lang.t("mods.durability_type.flint_and_steel");
			case "shield": return Lang.t("mods.durability_type.shield");
			case "elytra": return Lang.t("mods.durability_type.elytra");
			case "helmet": return Lang.t("mods.durability_type.helmet");
			case "chestplate": return Lang.t("mods.durability_type.chestplate");
			case "leggings": return Lang.t("mods.durability_type.leggings");
			case "boots": return Lang.t("mods.durability_type.boots");
			default: return id;
		}
	}

	/** The shown name of the material tier {@code id}. */
	static String tierLabel(String id) {
		switch (id) {
			case "wood": return Lang.t("mods.durability_tier.wood");
			case "stone": return Lang.t("mods.durability_tier.stone");
			case "gold": return Lang.t("mods.durability_tier.gold");
			case "iron": return Lang.t("mods.durability_tier.iron");
			case "diamond": return Lang.t("mods.durability_tier.diamond");
			case "netherite": return Lang.t("mods.durability_tier.netherite");
			default: return id;
		}
	}

	private static void types(Form f, ClientConfig c, Platform p) {
		f.section(Lang.t("mods.item_types"));
		List<String> ids = new ArrayList<String>();
		List<String> labels = new ArrayList<String>();
		for (String type : DurabilityWatch.TYPES) {
			if (p.hasItem(DurabilityWatch.sampleOfType(type))) {
				ids.add(type);
				labels.add(typeLabel(type));
			}
		}
		f.chips(ids.toArray(new String[0]), labels.toArray(new String[0]), c.durabilityTypes::contains,
				type -> DurabilityWatch.flip(c.durabilityTypes, type));
		f.section(Lang.t("mods.material"));
		ids.clear();
		labels.clear();
		for (String tier : DurabilityWatch.TIERS) {
			if (p.hasItem(DurabilityWatch.sampleOfTier(tier))) {
				ids.add(tier);
				labels.add(tierLabel(tier));
			}
		}
		f.chips(ids.toArray(new String[0]), labels.toArray(new String[0]), c.durabilityTiers::contains,
				tier -> DurabilityWatch.flip(c.durabilityTiers, tier));
		f.note(Lang.t("mods.nothing_picked_means_every_type_and_material"));
	}

	private static void items(Host host, Form f, ClientConfig c, Platform p) {
		f.section(Lang.t("mods.chosen_items"));
		if (search == null) {
			search = new TextField(Lang.t("mods.search_items"), MAX_QUERY, TextField.ANY);
		}
		final List<String> all = p.damageableItems();
		f.search(search);
		f.button(Lang.t("mods.add_item_in_hand"), () -> addHeld(host, c, p, all));
		if (all.isEmpty()) {
			f.note(Lang.t("mods.join_a_world_to_pick_items"));
			return;
		}
		String query = search.text().trim().toLowerCase(Locale.ROOT);
		List<String> shown = new ArrayList<String>();
		for (String path : all) {
			if (query.isEmpty() || path.contains(query.replace(' ', '_')) || ItemRow.nameOf(path).toLowerCase(Locale.ROOT).contains(query)) {
				shown.add(path);
			}
		}
		f.itemRows(shown, c.durabilityItems::contains, path -> DurabilityWatch.flip(c.durabilityItems, path));
		if (shown.isEmpty()) {
			f.note(Lang.t("mods.no_items_match"));
		} else if (c.durabilityItems.isEmpty()) {
			f.note(Lang.t("mods.nothing_chosen_nothing_is_watched"));
		}
	}

	/** The item in hand joins the chosen ones. */
	private static void addHeld(Host host, ClientConfig c, Platform p, List<String> damageable) {
		String held = p.heldItemName(false);
		if (held == null || !damageable.contains(held)) {
			Notices.post(Lang.t("mods.low_durability"), Lang.t(held == null ? "mods.nothing_in_your_hand" : "mods.that_item_does_not_wear_out"));
			return;
		}
		if (!c.durabilityItems.contains(held)) {
			c.durabilityItems.add(held);
			com.arcticlauncher.client.ArcticClient.saveConfig();
		}
		host.rebuild();
	}
}
