package com.arcticlauncher.client.nbt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class NbtAutocompleteTest {
	private static final String MODERN = "1.21.11";
	private static final String NEWEST = "26.4.1";
	private static final String LEGACY = "1.8.9";
	private static final String PRE_COMPONENTS = "1.20.4";

	/** Suggestions for {@code line}, the cursor where its {@code |} is. */
	private static List<NbtAutocomplete.Suggestion> at(String version, String line) {
		int cursor = line.indexOf('|');
		String input = line.substring(0, cursor) + line.substring(cursor + 1);
		return NbtAutocomplete.suggest(input, cursor, false, version, true, NbtSchema.get());
	}

	private static List<String> texts(String version, String line) {
		List<String> out = new ArrayList<String>();
		for (NbtAutocomplete.Suggestion s : at(version, line)) {
			out.add(s.text);
		}
		return out;
	}

	private static NbtAutocomplete.Suggestion find(String version, String line, String text) {
		for (NbtAutocomplete.Suggestion s : at(version, line)) {
			if (s.text.equals(text)) {
				return s;
			}
		}
		return null;
	}

	// ---------------------------------------------------------------- schema

	@Test
	void bundledSchemaLoadsAndCoversEntitiesBlocksAndItems() {
		NbtSchema schema = NbtSchema.loadBundled();
		assertTrue(schema != NbtSchema.EMPTY, "schema.json is bundled and parses");
		assertTrue(schema.structs.size() > 300, "compounds: " + schema.structs.size());
		assertTrue(schema.dispatch.get("entity").size() > 100, "entity types");
		assertTrue(schema.dispatch.get("block").size() > 100, "block entities");
		assertTrue(schema.dispatch.get("item").size() > 50, "item tags");
		assertTrue(schema.dispatch.get("data_component").size() > 80, "data components");
		assertEquals("zombie_pigman", schema.legacyEntities.get("PigZombie"));
		for (String base : new String[] {"EntityBase", "LivingEntity", "MobBase", "BlockEntity", "ItemBase", "ItemStack", "AnyEntity"}) {
			assertNotNull(schema.structs.get(base), base);
		}
	}

	@Test
	void everySchemaReferenceResolves() {
		NbtSchema schema = NbtSchema.get();
		List<String> bad = new ArrayList<String>();
		for (java.util.Map.Entry<String, NbtSchema.Struct> e : schema.structs.entrySet()) {
			for (NbtSchema.Variant s : e.getValue().spreads) {
				if (!s.spec.startsWith("@") && !schema.structs.containsKey(s.spec)) {
					bad.add(e.getKey() + " spreads " + s.spec);
				}
			}
			for (java.util.Map.Entry<String, List<NbtSchema.Variant>> f : e.getValue().fields.entrySet()) {
				for (NbtSchema.Variant v : f.getValue()) {
					String spec = v.spec;
					while (spec.startsWith("[")) {
						spec = spec.substring(1);
					}
					if (spec.startsWith("{") && !schema.structs.containsKey(spec.substring(1, spec.length() - 1))
							|| spec.startsWith("<") && !schema.enums.containsKey(spec.substring(1, spec.length() - 1))) {
						bad.add(e.getKey() + "." + f.getKey() + " " + v.spec);
					}
				}
			}
		}
		assertTrue(bad.isEmpty(), bad.toString());
	}

	@Test
	void versionsCompareNumerically() {
		assertTrue(NbtVersion.compare(NbtVersion.parse("1.8.9"), NbtVersion.parse("1.13")) < 0);
		assertTrue(NbtVersion.compare(NbtVersion.parse("1.21.11"), NbtVersion.parse("1.21.5")) > 0);
		assertTrue(NbtVersion.compare(NbtVersion.parse("26.1"), NbtVersion.parse("1.21.11")) > 0);
		assertEquals(0, NbtVersion.compare(NbtVersion.parse("1.20"), NbtVersion.parse("1.20.0")));
		assertTrue(NbtVersion.atLeast(NbtVersion.parse("26.1-snapshot-3"), "26.1"));
		assertTrue(NbtVersion.atLeast(NbtVersion.parse(null), "99"));
	}

	// ---------------------------------------------------------------- when it stays quiet

	@Test
	void switchedOffReturnsNothing() {
		assertTrue(NbtAutocomplete.suggest("/summon zombie ~ ~ ~ {", 22, false, MODERN, false, NbtSchema.get()).isEmpty());
	}

	@Test
	void plainChatReturnsNothing() {
		assertTrue(texts(MODERN, "summon zombie ~ ~ ~ {|").isEmpty());
		assertTrue(texts(MODERN, "hello {No|").isEmpty());
		// A command box takes commands without the slash.
		assertFalse(NbtAutocomplete.suggest("summon zombie ~ ~ ~ {No", 23, true, MODERN, true, NbtSchema.get()).isEmpty());
	}

	@Test
	void commandsWithoutNbtReturnNothing() {
		assertTrue(texts(MODERN, "/gamemode crea|").isEmpty());
		assertTrue(texts(MODERN, "/tp @p ~ ~ ~|").isEmpty());
		assertTrue(texts(MODERN, "/tellraw @a {\"text\":\"hi\",|").isEmpty(), "JSON text isn't NBT");
		assertTrue(texts(MODERN, "/setblock ~ ~ ~ oak_stairs[fac|").isEmpty(), "block states are vanilla's");
	}

	@Test
	void oddInputNeverThrows() {
		String[] lines = {"", "/", "/{", "/}", "/]]]{{{", "/summon zombie ~ ~ ~ {{{{", "/summon zombie ~ ~ ~ {]", "/summon zombie ~ ~ ~ {CustomName:\"\\",
				"/summon zombie ~ ~ ~ {CustomName:'it\\'s", "/give @p stone{display:{Name:\"\\\"x\\\"\"}}}}]]", "/summon zombie ~ ~ ~ {Pos:[0:1d,1:",
				"/data modify entity @s Inventory[{Slot:0b}].tag.display set value {", "/summon zombie ~ ~ ~ {HandItems:[I;", "/execute run run run {",
				"/@e[nbt={", "/give @p diamond_sword[enchantments={levels:{", "/summon \"zombie ~ ~ ~ {", "/summon zombie ~ ~ ~ {\"", "/summon zombie ~ ~ ~ {:,:,:"};
		for (String version : new String[] {LEGACY, "1.12.2", "1.16.5", PRE_COMPONENTS, MODERN, NEWEST, null, "garbage"}) {
			for (String line : lines) {
				for (int cursor = 0; cursor <= line.length(); cursor++) {
					NbtAutocomplete.suggest(line, cursor, false, version, true, NbtSchema.get());
					NbtAutocomplete.suggest(line, cursor, true, version, true, NbtSchema.get());
				}
			}
		}
		assertTrue(NbtAutocomplete.suggest("/summon zombie ~ ~ ~ {", 99, false, MODERN, true, NbtSchema.get()).isEmpty());
		assertTrue(NbtAutocomplete.suggest(null, 0, false, MODERN, true, NbtSchema.get()).isEmpty());
		assertTrue(NbtAutocomplete.suggest("/summon zombie ~ ~ ~ {", 5, false, MODERN, true, NbtSchema.EMPTY).isEmpty());
	}

	// ---------------------------------------------------------------- keys

	@Test
	void summonOffersTheEntitysTagsWithTypes() {
		List<String> keys = texts(MODERN, "/summon zombie ~ ~ ~ {|");
		assertTrue(keys.contains("NoAI:"), keys.toString());
		assertTrue(keys.contains("IsBaby:"));
		assertTrue(keys.contains("CustomName:"));
		assertTrue(keys.contains("Health:"));
		assertFalse(keys.contains("Fuse:"), "a creeper's tag");
		assertEquals("[boolean]", find(MODERN, "/summon zombie ~ ~ ~ {|", "NoAI:").label);
		assertEquals("[float]", find(MODERN, "/summon zombie ~ ~ ~ {|", "Health:").label);
		assertEquals("[list]", find(MODERN, "/summon zombie ~ ~ ~ {|", "Tags:").label);
		assertEquals("[compound]", find(MODERN, "/summon zombie ~ ~ ~ {|", "Brain:").label);
		assertEquals("[short]", find(MODERN, "/summon creeper ~ ~ ~ {|", "Fuse:").label);
	}

	@Test
	void prefixMatchesIgnoringCaseAndReplacesTheWord() {
		assertEquals(java.util.Arrays.asList("NoAI:", "NoGravity:"), texts(MODERN, "/summon zombie ~ ~ ~ {no|"));
		NbtAutocomplete.Suggestion s = find(MODERN, "/summon zombie ~ ~ ~ {Silent:1b,cust|", "CustomName:");
		assertNotNull(s);
		String input = "/summon zombie ~ ~ ~ {Silent:1b,cust";
		assertEquals("/summon zombie ~ ~ ~ {Silent:1b,CustomName:", s.apply(input));
	}

	@Test
	void cursorInTheMiddleReplacesTheWholeKey() {
		String line = "/summon zombie ~ ~ ~ {NoA|I:1b,Silent:1b}";
		NbtAutocomplete.Suggestion s = find(MODERN, line, "NoAI:");
		assertNotNull(s, texts(MODERN, line).toString());
		String input = line.replace("|", "");
		assertEquals("/summon zombie ~ ~ ~ {NoAI:1b,Silent:1b}", s.apply(input));
		assertFalse(texts(MODERN, line).contains("Silent:"), "Silent is already after the cursor");
	}

	@Test
	void keysAlreadyInTheCompoundAreLeftOutButNotInOtherCompounds() {
		List<String> keys = texts(MODERN, "/summon zombie ~ ~ ~ {NoAI:1b,CustomName:'\"a\"',|");
		assertFalse(keys.contains("NoAI:"));
		assertFalse(keys.contains("CustomName:"));
		assertTrue(keys.contains("Silent:"));
		// Same key again inside a passenger: allowed.
		List<String> inner = texts(MODERN, "/summon zombie ~ ~ ~ {NoAI:1b,Passengers:[{id:\"minecraft:skeleton\",|");
		assertTrue(inner.contains("NoAI:"), inner.toString());
		assertFalse(inner.contains("id:"));
		// And in a sibling compound of a list.
		List<String> sibling = texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:\"zombie\",NoAI:1b},{id:\"zombie\",|");
		assertTrue(sibling.contains("NoAI:"), sibling.toString());
	}

	@Test
	void nestedCompoundsAndListsResolveToTheirOwnSchema() {
		List<String> display = texts(PRE_COMPONENTS, "/give @p diamond_sword{display:{|");
		assertTrue(display.contains("Name:") && display.contains("Lore:"), display.toString());
		List<String> ench = texts(PRE_COMPONENTS, "/give @p diamond_sword{Enchantments:[{|");
		assertTrue(ench.contains("id:") && ench.contains("lvl:"), ench.toString());
		List<String> attr = texts(PRE_COMPONENTS, "/give @p diamond_sword{AttributeModifiers:[{AttributeName:\"generic.attack_damage\",|");
		assertTrue(attr.contains("Amount:") && attr.contains("Operation:") && attr.contains("Slot:"), attr.toString());
		List<String> fireworks = texts(PRE_COMPONENTS, "/give @p firework_rocket{Fireworks:{Explosions:[{|");
		assertTrue(fireworks.contains("Colors:") && fireworks.contains("Flicker:") && fireworks.contains("Type:"), fireworks.toString());
		List<String> pose = texts(MODERN, "/summon armor_stand ~ ~ ~ {Pose:{|");
		assertTrue(pose.contains("Head:") && pose.contains("LeftArm:"), pose.toString());
		List<String> hand = texts(PRE_COMPONENTS, "/summon zombie ~ ~ ~ {HandItems:[{|");
		assertTrue(hand.contains("id:") && hand.contains("Count:") && hand.contains("tag:"), hand.toString());
		List<String> itemTag = texts(PRE_COMPONENTS, "/summon zombie ~ ~ ~ {HandItems:[{id:\"minecraft:diamond_sword\",Count:1b,tag:{|");
		assertTrue(itemTag.contains("Enchantments:") && itemTag.contains("Unbreakable:"), itemTag.toString());
	}

	@Test
	void stringsWithBracesQuotesAndEscapesDoNotConfuseNesting() {
		List<String> keys = texts(MODERN, "/summon zombie ~ ~ ~ {CustomName:'{\"text\":\"a}b\\'\"}',|");
		assertTrue(keys.contains("NoAI:"), keys.toString());
		assertFalse(keys.contains("CustomName:"));
		List<String> keys2 = texts(MODERN, "/summon zombie ~ ~ ~ {CustomName:\"say \\\"{hi]\\\"\",Silent:1b,|");
		assertTrue(keys2.contains("NoAI:"), keys2.toString());
		assertFalse(keys2.contains("Silent:"));
		// The cursor inside a quoted value is not a key.
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {CustomName:\"No|").isEmpty());
	}

	@Test
	void unclosedAndStrayBracketsAreReadLeniently() {
		NbtAutocomplete.suggest("/summon zombie ~ ~ ~ {Brain:{memories:{}},]", 41, false, MODERN, true, NbtSchema.get());
		List<String> keys = texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:\"pig\"}],|");
		assertTrue(keys.contains("NoAI:"), keys.toString());
		assertFalse(keys.contains("Passengers:"));
		// After the compound closes, nothing.
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {NoAI:1b} |").isEmpty());
	}

	// ---------------------------------------------------------------- ids

	@Test
	void idsWithAndWithoutNamespaceAndUnknownIdsFallBack() {
		assertEquals(texts(MODERN, "/summon minecraft:creeper ~ ~ ~ {|"), texts(MODERN, "/summon creeper ~ ~ ~ {|"));
		assertTrue(texts(MODERN, "/summon creeper ~ ~ ~ {|").contains("Fuse:"));
		List<String> modded = texts(MODERN, "/summon somemod:robot ~ ~ ~ {|");
		assertTrue(modded.contains("NoAI:") && modded.contains("CustomName:") && modded.contains("Health:"), modded.toString());
		assertFalse(modded.contains("Fuse:"));
		List<String> moddedBlock = texts(MODERN, "/setblock ~ ~ ~ somemod:machine{|");
		assertFalse(moddedBlock.isEmpty(), "block entity base tags");
		List<String> moddedItem = texts(PRE_COMPONENTS, "/give @p somemod:wrench{|");
		assertTrue(moddedItem.contains("Unbreakable:") && moddedItem.contains("display:"), moddedItem.toString());
	}

	@Test
	void blockEntitiesBySetblockFillAndExecuteIfBlock() {
		List<String> chest = texts(MODERN, "/setblock ~ ~ ~ minecraft:chest[facing=north]{|");
		assertTrue(chest.contains("Items:") && chest.contains("LootTable:"), chest.toString());
		List<String> spawner = texts(MODERN, "/setblock ~ ~ ~ spawner{|");
		assertTrue(spawner.contains("SpawnData:") && spawner.contains("Delay:"), spawner.toString());
		assertTrue(texts(MODERN, "/fill ~ ~ ~ ~1 ~1 ~1 command_block{|").contains("Command:"));
		assertTrue(texts(MODERN, "/execute if block ~ ~ ~ beacon{|").contains("Levels:") || texts(MODERN, "/execute if block ~ ~ ~ beacon{|").contains("primary_effect:"));
		assertTrue(texts(MODERN, "/setblock ~ ~ ~ furnace{|").contains("BurnTime:") || texts(MODERN, "/setblock ~ ~ ~ furnace{|").contains("lit_time_remaining:"));
		List<String> items = texts(MODERN, "/setblock ~ ~ ~ chest{Items:[{|");
		assertTrue(items.contains("Slot:") && items.contains("id:"), items.toString());
	}

	@Test
	void legacyPascalCaseEntityNames() {
		assertTrue(texts(LEGACY, "/summon Zombie ~ ~ ~ {|").contains("IsBaby:"));
		assertTrue(texts(LEGACY, "/summon PigZombie ~ ~ ~ {|").contains("Anger:"));
		assertTrue(texts(LEGACY, "/summon PrimedTnt ~ ~ ~ {|").contains("Fuse:"));
		assertTrue(texts(LEGACY, "/summon FallingSand ~ ~ ~ {|").contains("Block:"), texts(LEGACY, "/summon FallingSand ~ ~ ~ {|").toString());
		assertTrue(texts(LEGACY, "/summon ArmorStand ~ ~ ~ {|").contains("ShowArms:"));
		assertTrue(texts(LEGACY, "/summon EntityHorse ~ ~ ~ {|").contains("Tame:"));
		assertTrue(texts(LEGACY, "/summon MinecartChest ~ ~ ~ {|").contains("Items:"));
		assertTrue(texts(LEGACY, "/summon VillagerGolem ~ ~ ~ {|").contains("PlayerCreated:"));
		assertTrue(texts(LEGACY, "/summon LavaSlime ~ ~ ~ {|").contains("Size:"));
		assertTrue(texts(LEGACY, "/summon Villager ~ ~ ~ {|").contains("Career:"));
		assertTrue(texts(LEGACY, "/summon WitherBoss ~ ~ ~ {|").contains("Invul:"));
		assertTrue(texts(LEGACY, "/summon FireworksRocketEntity ~ ~ ~ {|").contains("LifeTime:"));
		// 1.8's own tags, and none of 1.13+'s.
		List<String> zombie = texts(LEGACY, "/summon Zombie ~ ~ ~ {|");
		assertTrue(zombie.contains("Equipment:") && zombie.contains("Riding:") && zombie.contains("IsVillager:"), zombie.toString());
		assertFalse(zombie.contains("HandItems:"), "1.9+");
		assertFalse(zombie.contains("UUID:"), "1.16+");
	}

	@Test
	void legacyCommandShapes() {
		// 1.8: /give <player> <item> [amount] [data] [dataTag]
		List<String> give = texts(LEGACY, "/give @p diamond_sword 1 0 {|");
		assertTrue(give.contains("display:") && give.contains("ench:") || give.contains("display:") && give.contains("Enchantments:"), give.toString());
		assertTrue(texts(LEGACY, "/setblock ~ ~ ~ chest 0 replace {|").contains("Items:"));
		assertTrue(texts(LEGACY, "/setblock ~ ~ ~ mob_spawner 0 replace {|").contains("EntityId:"));
		assertTrue(texts(LEGACY, "/entitydata @e[type=Creeper,c=1] {|").contains("Fuse:"));
		assertFalse(texts(LEGACY, "/blockdata ~ ~ ~ {|").isEmpty());
		assertTrue(texts(LEGACY, "/testfor @a {|").contains("Inventory:"));
		assertTrue(texts("1.12.2", "/replaceitem entity @p slot.weapon.mainhand diamond_sword 1 0 {|").contains("Unbreakable:"));
		assertTrue(texts(LEGACY, "/summon Zombie ~ ~ ~ {Equipment:[{id:\"minecraft:stone\",tag:{display:{|").contains("Name:"));
	}

	@Test
	void legacyNumberedListItems() {
		List<String> keys = texts(LEGACY, "/summon Zombie ~ ~ ~ {Equipment:[0:{},1:{|");
		assertTrue(keys.contains("id:") && keys.contains("Count:"), keys.toString());
	}

	// ---------------------------------------------------------------- selectors

	@Test
	void selectorNbtUsesTheTypeOption() {
		assertTrue(texts(MODERN, "/kill @e[type=zombie,nbt={|").contains("IsBaby:"));
		assertTrue(texts(MODERN, "/kill @e[type=minecraft:creeper,nbt={|").contains("Fuse:"));
		assertTrue(texts(MODERN, "/kill @e[nbt={|},type=creeper]").contains("Fuse:"), "type after the nbt");
		List<String> any = texts(MODERN, "/kill @e[nbt={|");
		assertTrue(any.contains("NoAI:") && any.contains("Tags:"), any.toString());
		assertFalse(any.contains("Fuse:"));
		assertFalse(texts(MODERN, "/kill @e[type=!creeper,nbt={|").contains("Fuse:"));
		assertTrue(texts(MODERN, "/kill @e[nbt=!{|").contains("NoAI:"));
		List<String> player = texts(MODERN, "/tp @a[nbt={|");
		assertTrue(player.contains("Inventory:") && player.contains("SelectedItemSlot:"), player.toString());
		assertTrue(texts(MODERN, "/effect give @p[nbt={OnGround:1b,|").contains("Inventory:"));
		assertFalse(texts(MODERN, "/effect give @p[nbt={OnGround:1b,|").contains("OnGround:"));
		assertTrue(texts(MODERN, "/scoreboard players add @e[type=zombie,scores={a=1..},nbt={|").contains("IsBaby:"));
		assertTrue(texts(MODERN, "/tag @e[type=zombie,nbt={equipment:{mainhand:{|").contains("count:"));
		assertTrue(texts("1.20.1", "/tag @e[type=zombie,nbt={HandItems:[{|").contains("Count:"));
		assertTrue(texts(MODERN, "/team join red @e[type=villager,nbt={VillagerData:{|").contains("profession:"));
	}

	@Test
	void selectorsInsideStringsAreIgnored() {
		assertTrue(texts(MODERN, "/say \"@e[nbt={|").isEmpty());
	}

	// ---------------------------------------------------------------- /execute and /data

	@Test
	void commandsWithoutNbtGiveNothing() {
		String[] lines = {"/say hello{|", "/tag @a add foo{|", "/scoreboard players set x{|", "/execute as @a run say a{|", "/tellraw @a {|",
				"/execute as @a at @s tag @s add x{|", "/me hi{|", "/title @a title foo{|"};
		for (String version : new String[] {"1.7.10", LEGACY, "1.12.2", "1.16.5", PRE_COMPONENTS, MODERN, NEWEST}) {
			for (String line : lines) {
				assertTrue(at(version, line).isEmpty(), version + " " + line);
			}
		}
		assertTrue(at(LEGACY, "/execute @p ~ ~ ~ say a{|").isEmpty());
		assertTrue(at(MODERN, "/execute if entity @s say{|").isEmpty());
	}

	@Test
	void legacyExecuteChains() {
		assertTrue(texts("1.12.2", "/execute @p ~ ~ ~ summon Creeper ~ ~ ~ {|").contains("Fuse:"));
		assertTrue(texts("1.8.9", "/execute @a ~ ~ ~ detect ~ ~-1 ~ stone 0 give @p stone{|").contains("display:"));
		assertTrue(texts("1.8.9", "/execute @a ~ ~ ~ entitydata @e[type=Creeper] {|").contains("Fuse:"));
	}

	@Test
	void executeIfBlockKeepsWorking() {
		assertTrue(texts(MODERN, "/execute if block ~ ~ ~ chest{|").contains("Items:"));
		assertTrue(texts(MODERN, "/execute as @a unless block ~ ~ ~ beacon{|").size() > 0);
	}

	@Test
	void executeRunChains() {
		assertTrue(texts(MODERN, "/execute as @a at @s run summon creeper ~ ~ ~ {|").contains("Fuse:"));
		assertTrue(texts(MODERN, "/execute as @a run execute at @s run summon zombie ~ ~ ~ {No|").contains("NoAI:"));
		assertTrue(texts(MODERN, "/execute if entity @e[type=creeper,nbt={|] run say hi").contains("Fuse:"));
		assertTrue(texts(PRE_COMPONENTS, "/execute as @p run give @s stone{|").contains("display:"));
	}

	@Test
	void dataMergeAndModify() {
		assertTrue(texts(MODERN, "/data merge entity @e[type=creeper,limit=1] {|").contains("Fuse:"));
		assertTrue(texts(MODERN, "/data merge entity @s {|").contains("Inventory:"));
		assertFalse(texts(MODERN, "/data merge block ~ ~ ~ {|").isEmpty());
		List<String> inv = texts(PRE_COMPONENTS, "/data modify entity @s Inventory append value {|");
		assertTrue(inv.contains("Slot:") && inv.contains("id:"), inv.toString());
		List<String> display = texts(PRE_COMPONENTS, "/data modify entity @s SelectedItem.tag.display set value {|");
		assertTrue(display.contains("Name:"), display.toString());
	}

	// ---------------------------------------------------------------- values

	@Test
	void booleanValuesFollowTheVersion() {
		assertEquals(java.util.Arrays.asList("false", "true"), texts(MODERN, "/summon zombie ~ ~ ~ {NoAI:|"));
		assertEquals(java.util.Arrays.asList("0b", "1b"), texts(LEGACY, "/summon Zombie ~ ~ ~ {NoAI:|"));
		assertEquals(java.util.Arrays.asList("true"), texts(MODERN, "/summon zombie ~ ~ ~ {NoAI:t|"));
		NbtAutocomplete.Suggestion s = find(MODERN, "/summon zombie ~ ~ ~ {NoAI:t|}", "true");
		assertEquals("/summon zombie ~ ~ ~ {NoAI:true}", s.apply("/summon zombie ~ ~ ~ {NoAI:t}"));
		assertEquals("[boolean]", s.label);
	}

	@Test
	void enumValues() {
		List<String> slots = texts(PRE_COMPONENTS, "/give @p diamond_sword{AttributeModifiers:[{Slot:|");
		assertTrue(slots.contains("mainhand") && slots.contains("head") && slots.contains("feet"), slots.toString());
		List<String> shapes = texts(PRE_COMPONENTS, "/give @p firework_rocket{Fireworks:{Explosions:[{Type:|");
		assertTrue(shapes.contains("0b") && shapes.contains("4b"), shapes.toString());
		List<String> billboard = texts(MODERN, "/summon text_display ~ ~ ~ {billboard:|");
		assertTrue(billboard.contains("center") && billboard.contains("fixed"), billboard.toString());
	}

	@Test
	void entityIdValues() {
		List<String> ids = texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:\"minecraft:sk|");
		assertTrue(ids.contains("\"minecraft:skeleton\""), ids.toString());
		List<String> bare = texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:cre|");
		assertTrue(bare.contains("\"minecraft:creeper\""), bare.toString());
		NbtAutocomplete.Suggestion s = find(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:\"sk|", "\"minecraft:skeleton\"");
		assertEquals("/summon zombie ~ ~ ~ {Passengers:[{id:\"minecraft:skeleton\"", s.apply("/summon zombie ~ ~ ~ {Passengers:[{id:\"sk"));
		assertTrue(texts(LEGACY, "/summon Zombie ~ ~ ~ {Riding:{id:Cre|").contains("Creeper"));
		// The passenger's id picks its tags.
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{id:\"minecraft:creeper\",|").contains("Fuse:"));
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {Passengers:[{|,id:\"creeper\"}]}").contains("Fuse:"), "id after the cursor");
	}

	// ---------------------------------------------------------------- versions and components

	@Test
	void versionAwareTags() {
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {|").contains("equipment:"));
		assertFalse(texts(MODERN, "/summon zombie ~ ~ ~ {|").contains("HandItems:"), "replaced by equipment in 1.21.5");
		assertTrue(texts("1.20.1", "/summon zombie ~ ~ ~ {|").contains("HandItems:"));
		assertTrue(texts("1.20.1", "/summon zombie ~ ~ ~ {|").contains("ActiveEffects:"));
		assertTrue(texts(MODERN, "/summon zombie ~ ~ ~ {|").contains("active_effects:"));
		assertTrue(texts("1.12.2", "/summon zombie ~ ~ ~ {|").contains("UUIDMost:"));
		assertFalse(texts(MODERN, "/summon zombie ~ ~ ~ {|").contains("UUIDMost:"));
	}

	@Test
	void displayEntitiesAndOthers() {
		assertTrue(texts(MODERN, "/summon block_display ~ ~ ~ {|").contains("block_state:"));
		assertTrue(texts(MODERN, "/summon item_display ~ ~ ~ {|").contains("item_display:"));
		assertTrue(texts(MODERN, "/summon text_display ~ ~ ~ {|").contains("text:"));
		assertTrue(texts(MODERN, "/summon area_effect_cloud ~ ~ ~ {|").contains("Radius:"));
		assertTrue(texts(MODERN, "/summon axolotl ~ ~ ~ {|").contains("Variant:"));
		assertTrue(texts(MODERN, "/summon wolf ~ ~ ~ {|").contains("CollarColor:"));
		assertTrue(texts(MODERN, "/summon cat ~ ~ ~ {|").contains("CollarColor:"));
		assertTrue(texts(MODERN, "/summon horse ~ ~ ~ {|").contains("Tame:"));
		assertTrue(texts(MODERN, "/summon item ~ ~ ~ {|").contains("PickupDelay:"));
		assertTrue(texts(MODERN, "/summon firework_rocket ~ ~ ~ {|").contains("LifeTime:"));
		assertTrue(texts(MODERN, "/summon villager ~ ~ ~ {Offers:{Recipes:[{|").contains("buy:"));
	}

	@Test
	void itemBracesAreGoneFrom1205ButComponentsComplete() {
		assertTrue(texts(MODERN, "/give @p diamond_sword{|").isEmpty());
		List<String> comps = texts(MODERN, "/give @p diamond_sword[unbr|");
		assertTrue(comps.contains("unbreakable="), comps.toString());
		assertTrue(texts(MODERN, "/give @p diamond_sword[unbreakable={},|").contains("enchantments="));
		assertFalse(texts(MODERN, "/give @p diamond_sword[unbreakable={},|").contains("unbreakable="));
		List<String> inside = texts("1.21.4", "/give @p diamond_sword[custom_name='x',enchantments={|");
		assertTrue(inside.contains("levels:") && inside.contains("show_in_tooltip:"), inside.toString());
		// 1.21.5 made it a plain map of enchantments to levels: no fixed keys left.
		assertFalse(texts(MODERN, "/give @p diamond_sword[enchantments={|").contains("levels:"));
		assertFalse(texts(MODERN, "/give @p player_head[profile={|").isEmpty());
		assertTrue(texts(PRE_COMPONENTS, "/give @p diamond_sword[unbr|").isEmpty(), "no components before 1.20.5");
		// Components inside SNBT ({components:{...}}).
		List<String> nested = texts(MODERN, "/summon item ~ ~ ~ {Item:{id:\"minecraft:stone\",components:{|");
		assertTrue(nested.contains("custom_name:") || nested.contains("\"minecraft:custom_name\":"), nested.toString());
	}

	@Test
	void replacementRangeCoversTheTypedWord() {
		String input = "/summon zombie ~ ~ ~ {Cust";
		NbtAutocomplete.Suggestion s = at(MODERN, input + "|").get(0);
		assertEquals(input.indexOf("Cust"), s.start);
		assertEquals(input.length(), s.end);
		// An empty prefix inserts at the cursor.
		NbtAutocomplete.Suggestion e = at(MODERN, "/summon zombie ~ ~ ~ {|").get(0);
		assertEquals(e.start, e.end);
	}
}
