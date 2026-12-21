package com.arcticlauncher.client.nbt;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * NBT Autocomplete: the tags (and some values) that fit where the cursor is in a command's SNBT, from
 * vanilla's NBT shapes for the game version that runs. {@code /summon zombie ~ ~ ~ {No} → NoAI:},
 * {@code @e[type=creeper,nbt={Fu} → Fuse:}, {@code /give @p stone{display:{N} → Name:}, through
 * {@code /execute ... run} and any nesting of compounds and lists. Pure Java: the version adapters show
 * what this returns in their own suggestion list (or Tab, before 1.13). Nothing is sent anywhere.
 */
public final class NbtAutocomplete {
	/** One suggestion: replace {@code input[start, end)} with {@code text}. */
	public static final class Suggestion {
		public final int start;
		public final int end;
		public final String text;
		/** The type, like "[string]" or "[compound]" (a tooltip; not inserted). */
		public final String label;

		Suggestion(int start, int end, String text, String label) {
			this.start = start;
			this.end = end;
			this.text = text;
			this.label = label;
		}

		/** The input with this suggestion applied. */
		public String apply(String input) {
			return input.substring(0, start) + text + input.substring(end);
		}

		@Override
		public String toString() {
			return text + " " + label;
		}
	}

	/** At most this many suggestions (a long list scrolls; a few hundred would only cost time). */
	static final int LIMIT = 200;

	private NbtAutocomplete() {}

	/**
	 * Suggestions for the chat line or command box, using the client's switch and game version.
	 * {@code commandInput}: the box only takes commands (a command block), so no slash is needed.
	 */
	public static List<Suggestion> suggest(String input, int cursor, boolean commandInput) {
		ClientConfig c = ArcticClient.config();
		if (c == null || !c.nbtAutocomplete) {
			return Collections.emptyList();
		}
		Platform p = ArcticClient.platform();
		return suggest(input, cursor, commandInput, p == null ? null : p.minecraftVersion(), true, null);
	}

	/** {@code schema} null: the bundled one (read on first use). */
	static List<Suggestion> suggest(String input, int cursor, boolean commandInput, String version, boolean enabled, NbtSchema schema) {
		if (!enabled || input == null || cursor < 0 || cursor > input.length()) {
			return Collections.emptyList();
		}
		int base;
		if (input.startsWith("/")) {
			base = 1;
		} else if (commandInput) {
			base = 0;
		} else {
			return Collections.emptyList();
		}
		// Cheap test first: no bracket before the cursor, no NBT (and no schema read).
		if (input.lastIndexOf('{', cursor - 1) < base && input.lastIndexOf('[', cursor - 1) < base) {
			return Collections.emptyList();
		}
		try {
			NbtScanner scan = NbtScanner.scan(input, base, cursor);
			NbtScanner.Context ctx = scan.context();
			if (ctx.stack.isEmpty()) {
				return Collections.emptyList();
			}
			return new Resolver(schema == null ? NbtSchema.get() : schema, NbtVersion.parse(version), scan, ctx, input, cursor).suggest();
		} catch (RuntimeException e) {
			// Never let odd input break typing a command.
			return Collections.emptyList();
		}
	}

	/** Turns the scanner's context into suggestions. */
	private static final class Resolver {
		private final NbtSchema schema;
		private final int[] version;
		private final NbtScanner scan;
		private final NbtScanner.Context ctx;
		private final String input;
		private final int cursor;

		Resolver(NbtSchema schema, int[] version, NbtScanner scan, NbtScanner.Context ctx, String input, int cursor) {
			this.schema = schema;
			this.version = version;
			this.scan = scan;
			this.ctx = ctx;
			this.input = input;
			this.cursor = cursor;
		}

		List<Suggestion> suggest() {
			List<NbtScanner.Frame> stack = ctx.stack;
			NbtScanner.Frame top = stack.get(stack.size() - 1);
			NbtScanner.Frame root = stack.get(0);
			// An item's components ({@code stone[custom_name=...]}, 1.20.5+).
			if (root.kind == NbtScanner.IDLIST) {
				if (!itemComponents(root)) {
					return Collections.emptyList();
				}
				if (top == root) {
					return isKeyState() ? componentNames(root) : componentValue(root);
				}
				NbtScanner.Frame first = stack.get(1);
				List<String> types = filter(dispatched("data_component", first.key), first.kind);
				return descendAndSuggest(types, 1);
			}
			if (root.kind == NbtScanner.SELECTOR) {
				if (stack.size() < 2 || stack.get(1).kind != NbtScanner.COMPOUND || !"nbt".equals(stack.get(1).key)) {
					return Collections.emptyList();
				}
				return descendAndSuggest(selectorEntity(root), 1);
			}
			if (root.kind != NbtScanner.COMPOUND) {
				return Collections.emptyList();
			}
			return descendAndSuggest(commandRoot(root), 0);
		}

		private boolean isKeyState() {
			return ctx.state == NbtScanner.KEY_START || ctx.state == NbtScanner.KEY || ctx.state == NbtScanner.KEY_QUOTED;
		}

		private boolean isValueState() {
			return ctx.state == NbtScanner.VALUE_START || ctx.state == NbtScanner.VALUE || ctx.state == NbtScanner.VALUE_QUOTED;
		}

		/** From the types of stack[from] (a compound or list), down to the cursor's frame; then its keys or values. */
		private List<Suggestion> descendAndSuggest(List<String> types, int from) {
			List<NbtScanner.Frame> stack = ctx.stack;
			types = filter(types, stack.get(from).kind);
			for (int k = from + 1; k < stack.size() && !types.isEmpty(); k++) {
				NbtScanner.Frame parent = stack.get(k - 1);
				NbtScanner.Frame child = stack.get(k);
				List<String> next;
				if (parent.kind == NbtScanner.COMPOUND) {
					Fields fields = fields(types, parent);
					List<String> field = fields.types.get(child.key);
					next = field == null ? Collections.<String>emptyList() : resolve(field, parent);
				} else if (parent.kind == NbtScanner.LIST) {
					next = elements(types, parent);
				} else {
					next = Collections.emptyList();
				}
				types = filter(next, child.kind);
			}
			if (types.isEmpty()) {
				return Collections.emptyList();
			}
			NbtScanner.Frame top = stack.get(stack.size() - 1);
			if (top.kind == NbtScanner.COMPOUND) {
				Fields fields = fields(types, top);
				if (isKeyState()) {
					return keys(fields, top);
				}
				if (isValueState() && ctx.currentKey != null) {
					List<String> field = fields.types.get(ctx.currentKey);
					String registry = fields.idKeys.get(ctx.currentKey);
					return values(field == null ? Collections.<String>emptyList() : resolve(field, top), registry);
				}
				return Collections.emptyList();
			}
			if (top.kind == NbtScanner.LIST && isValueState()) {
				return values(elements(types, top), null);
			}
			return Collections.emptyList();
		}

		// ---------------------------------------------------------------- where the root compound comes from

		/** The type of a top-level compound, from the command and the argument it is in. */
		private List<String> commandRoot(NbtScanner.Frame root) {
			List<String> words = new ArrayList<String>(scan.words);
			int index = root.word;
			String head = root.head == null ? "" : root.head;
			// /execute ... run <command>, as often as it's chained.
			while (!words.isEmpty() && "execute".equals(command(words.get(0)))) {
				int run = -1;
				if (NbtVersion.atLeast(version, "1.13")) {
					for (int i = 1; i < index && i < words.size(); i++) {
						if ("run".equals(words.get(i))) {
							run = i;
						}
					}
				} else {
					// Before 1.13: /execute <entity> <x> <y> <z> [detect <x> <y> <z> <block> <data>] <command>
					int at = "detect".equals(word(words, 5)) ? 11 : 5;
					run = at < index && at < words.size() ? at - 1 : -1;
				}
				if (run < 0) {
					return executeBlock(head, words, index);
				}
				words = new ArrayList<String>(words.subList(run + 1, words.size()));
				index -= run + 1;
			}
			if (words.isEmpty() || index < 0) {
				return Collections.emptyList();
			}
			String cmd = command(words.get(0));
			boolean hasHead = !head.isEmpty();
			switch (cmd) {
				case "summon":
					return index >= 2 ? entity(word(words, 1)) : Collections.<String>emptyList();
				case "give":
				case "clear":
					return item(hasHead ? head : index >= 3 ? word(words, 2) : null);
				case "setblock":
				case "testforblock":
					return block(hasHead ? head : word(words, 4));
				case "fill":
					return block(hasHead ? head : word(words, 7));
				case "blockdata":
					return block(null);
				case "entitydata":
				case "testfor":
					return selectorOrPlayer(scanWord(1, words));
				case "replaceitem":
					if (hasHead) {
						return item(head);
					}
					return item("block".equals(word(words, 1)) ? word(words, 6) : word(words, 4));
				case "item":
					return hasHead ? item(head) : Collections.<String>emptyList();
				case "particle":
					if (!hasHead) {
						return Collections.emptyList();
					}
					String kind = strip(word(words, 1));
					return "item".equals(kind) ? item(head) : block(head);
				case "data":
					return data(words, index);
				default:
					return Collections.emptyList();
			}
		}

		/** {@code data merge entity <target> {...}}, {@code data modify block x y z <path> set value {...}}. */
		private List<String> data(List<String> words, int index) {
			String action = word(words, 1);
			String target = word(words, 2);
			List<String> type;
			int pathAt;
			if ("entity".equals(target)) {
				type = selectorOrPlayer(scanWord(3, words));
				pathAt = 4;
			} else if ("block".equals(target)) {
				type = block(null);
				pathAt = 6;
			} else {
				return Collections.emptyList();
			}
			if ("merge".equals(action)) {
				return type;
			}
			if (!"modify".equals(action) || index <= pathAt + 1) {
				return Collections.emptyList();
			}
			String op = word(words, pathAt + 1);
			List<String> at = path(type, word(words, pathAt));
			if ("append".equals(op) || "prepend".equals(op) || "insert".equals(op)) {
				return elements(at, null);
			}
			return at;
		}

		/** The index in the scanner's words of words[i] (after an /execute prefix was cut). */
		private int scanWord(int i, List<String> words) {
			return scan.words.size() - words.size() + i;
		}

		/** An NBT path ({@code Inventory[0].tag.display}) from a compound type. */
		private List<String> path(List<String> types, String path) {
			if (path == null) {
				return Collections.emptyList();
			}
			for (String part : splitPath(path)) {
				int bracket = indexOfAny(part, "[{");
				String name = bracket < 0 ? part : part.substring(0, bracket);
				if (name.length() > 1 && (name.charAt(0) == '"' || name.charAt(0) == '\'')) {
					name = name.substring(1, name.length() - 1);
				}
				if (!name.isEmpty()) {
					List<String> field = fields(filter(types, NbtScanner.COMPOUND), null).types.get(name);
					types = field == null ? Collections.<String>emptyList() : resolve(field, null);
				}
				for (int i = Math.max(bracket, 0); bracket >= 0 && i < part.length(); i++) {
					if (part.charAt(i) == '[') {
						types = elements(types, null);
					}
				}
			}
			return types;
		}

		/** {@code execute if|unless block <x> <y> <z> <block>{...}} (1.13+): the one /execute test that takes block NBT. */
		private List<String> executeBlock(String head, List<String> words, int index) {
			if (head.isEmpty() || !NbtVersion.atLeast(version, "1.13") || index < 5 || index >= words.size()) {
				return Collections.emptyList();
			}
			String test = strip(word(words, index - 5));
			if (!"block".equals(word(words, index - 4)) || !("if".equals(test) || "unless".equals(test))) {
				return Collections.emptyList();
			}
			return block(head);
		}

		private List<String> entity(String id) {
			if (id == null) {
				return fallback("entity");
			}
			String modern = schema.legacyEntities.get(stripNamespace(id));
			String key = modern != null ? modern : normalize(id);
			List<String> out = dispatched("entity", key);
			if (out.isEmpty() && schema.entry("entity", key) != null) {
				// A known entity whose shape the schema dates later than this version: its newest shape.
				out = anyVersion(schema.entry("entity", key));
			}
			return out.isEmpty() ? fallback("entity") : out;
		}

		private List<String> block(String id) {
			if (id == null) {
				return fallback("block");
			}
			String b = normalize(id);
			int state = b.indexOf('[');
			if (state >= 0) {
				b = b.substring(0, state);
			}
			List<String> out = dispatched("block", b);
			if (out.isEmpty()) {
				out = dispatched("block_entity", b);
			}
			if (out.isEmpty() && schema.legacyBlocks.containsKey(b)) {
				String modern = schema.legacyBlocks.get(b);
				out = dispatched("block", modern);
				if (out.isEmpty()) {
					out = dispatched("block_entity", modern);
				}
			}
			return out.isEmpty() ? fallback("block") : out;
		}

		/** An item's NBT in braces (the legacy {@code tag}): gone in 1.20.5, where items take [components]. */
		private List<String> item(String id) {
			if (NbtVersion.atLeast(version, "1.20.5")) {
				return Collections.emptyList();
			}
			if (id == null) {
				return fallback("item");
			}
			String i = normalize(id);
			List<String> out = dispatched("item", i);
			if (out.isEmpty() && schema.legacyItems.containsKey(i)) {
				out = dispatched("item", schema.legacyItems.get(i));
			}
			return out.isEmpty() ? fallback("item") : out;
		}

		/** Shared tags for an id nothing describes (a modded one): a mob's, a block entity's, an item's. */
		private List<String> fallback(String registry) {
			String name = "entity".equals(registry) ? "MobBase" : "block".equals(registry) ? "BlockEntity" : "item".equals(registry) ? "ItemBase" : null;
			if (name == null || !schema.structs.containsKey(name)) {
				List<String> unknown = holding(schema.entry(registry, "%unknown"));
				return unknown;
			}
			return Collections.singletonList("{" + name + "}");
		}

		/** The entity a selector or name stands for in the scanner's word {@code i}. */
		private List<String> selectorOrPlayer(int i) {
			String w = i < scan.words.size() ? scan.words.get(i) : null;
			if (w == null) {
				return fallback("entity");
			}
			if (!w.startsWith("@")) {
				return entity("player");
			}
			for (NbtScanner.Frame f : scan.tops) {
				if (f.word == i && f.kind == NbtScanner.SELECTOR) {
					return selectorEntity(f);
				}
			}
			return selectorEntity(null, w);
		}

		private List<String> selectorEntity(NbtScanner.Frame selector) {
			return selectorEntity(selector, selector.head);
		}

		/** @e[type=zombie] is a zombie; @a, @p, @r and @s (typed in chat: you) are players; @e without a type, any entity. */
		private List<String> selectorEntity(NbtScanner.Frame selector, String head) {
			Object type = selector == null ? null : selector.entries.get("type");
			if (type instanceof String && !((String) type).isEmpty()) {
				String t = (String) type;
				if (t.startsWith("!") || t.startsWith("#")) {
					return fallback("entity");
				}
				return entity(t);
			}
			String h = head == null ? "" : head.trim();
			if (h.startsWith("@a") || h.startsWith("@p") || h.startsWith("@r") || h.startsWith("@s")) {
				return entity("player");
			}
			return fallback("entity");
		}

		// ---------------------------------------------------------------- item components (1.20.5+)

		private boolean itemComponents(NbtScanner.Frame root) {
			if (!NbtVersion.atLeast(version, "1.20.5") || root.head == null || root.head.isEmpty()) {
				return false;
			}
			List<String> words = new ArrayList<String>(scan.words);
			int index = root.word;
			while (!words.isEmpty() && "execute".equals(command(words.get(0)))) {
				int run = words.indexOf("run");
				if (run < 0 || run >= index) {
					return false;
				}
				words = new ArrayList<String>(words.subList(run + 1, words.size()));
				index -= run + 1;
			}
			if (words.isEmpty()) {
				return false;
			}
			String cmd = command(words.get(0));
			return "give".equals(cmd) || "clear".equals(cmd) || "item".equals(cmd) || "replaceitem".equals(cmd)
					|| "particle".equals(cmd) && "item".equals(strip(word(words, 1)));
		}

		private List<Suggestion> componentNames(NbtScanner.Frame root) {
			Map<String, List<NbtSchema.Variant>> table = schema.dispatch.get("data_component");
			if (table == null) {
				return Collections.emptyList();
			}
			String typed = ctx.typed;
			boolean removal = typed.startsWith("!");
			String prefix = stripNamespace(removal ? typed.substring(1) : typed);
			Set<String> present = present(root);
			List<Suggestion> out = new ArrayList<Suggestion>();
			int start = ctx.tokenStart >= 0 ? ctx.tokenStart : cursor;
			int end = extend(cursor, '=');
			for (Map.Entry<String, List<NbtSchema.Variant>> e : table.entrySet()) {
				String name = e.getKey();
				List<String> types = holding(e.getValue());
				if (name.startsWith("%") || types.isEmpty() || present.contains(name) || present.contains("minecraft:" + name) || !matches(name, prefix)) {
					continue;
				}
				out.add(new Suggestion(start, end, (removal ? "!" : "") + name + (removal ? "" : "="), labelOf(types)));
			}
			return sorted(out, prefix);
		}

		private List<Suggestion> componentValue(NbtScanner.Frame root) {
			if (!isValueState() || ctx.currentKey == null) {
				return Collections.emptyList();
			}
			return values(dispatched("data_component", ctx.currentKey), null);
		}

		// ---------------------------------------------------------------- types

		/** The fields of a set of compound types, read in {@code frame} (whose ids pick dispatched parts). */
		private Fields fields(List<String> types, NbtScanner.Frame frame) {
			Fields out = new Fields();
			Set<String> seen = new HashSet<String>();
			for (String t : types) {
				expand(t, frame, out, seen);
			}
			return out;
		}

		private void expand(String spec, NbtScanner.Frame frame, Fields out, Set<String> seen) {
			if (spec.startsWith("@")) {
				for (String s : resolve(Collections.singletonList(spec), frame)) {
					expand(s, frame, out, seen);
				}
				return;
			}
			if (!spec.startsWith("{") || !seen.add(spec)) {
				return;
			}
			NbtSchema.Struct st = schema.structs.get(spec.substring(1, spec.length() - 1));
			if (st == null) {
				return;
			}
			for (NbtSchema.Variant s : st.spreads) {
				if (!s.holds(version)) {
					continue;
				}
				if (s.spec.startsWith("@")) {
					noteIdKey(s.spec, out);
					expand(s.spec, frame, out, seen);
				} else {
					expand("{" + s.spec + "}", frame, out, seen);
				}
			}
			for (Map.Entry<String, List<NbtSchema.Variant>> f : st.fields.entrySet()) {
				List<String> held = holding(f.getValue());
				if (held.isEmpty()) {
					continue;
				}
				for (String h : held) {
					if (h.startsWith("@")) {
						noteIdKey(h, out);
					}
				}
				List<String> list = out.types.get(f.getKey());
				if (list == null) {
					out.types.put(f.getKey(), new ArrayList<String>(held));
				} else {
					for (String h : held) {
						if (!list.contains(h)) {
							list.add(h);
						}
					}
				}
			}
			if (st.keyRegistry != null) {
				Map<String, List<NbtSchema.Variant>> table = schema.dispatch.get(st.keyRegistry);
				if (table != null) {
					for (Map.Entry<String, List<NbtSchema.Variant>> e : table.entrySet()) {
						List<String> held = holding(e.getValue());
						if (!e.getKey().startsWith("%") && !held.isEmpty() && !out.types.containsKey(e.getKey())) {
							out.types.put(e.getKey(), new ArrayList<String>(held));
						}
					}
				}
			}
		}

		/** {@code @entity:id}: the compound's {@code id} names an entity (its values are entity ids). */
		private static void noteIdKey(String spec, Fields out) {
			int colon = spec.indexOf(':');
			if (colon > 0) {
				String key = spec.substring(colon + 1);
				if (key.indexOf('.') < 0 && !key.startsWith("%")) {
					out.idKeys.put(key, spec.substring(1, colon));
				}
			}
		}

		/** Dispatched types ({@code @item:id}) replaced by what the ids in {@code frame} pick. */
		private List<String> resolve(List<String> types, NbtScanner.Frame frame) {
			List<String> out = new ArrayList<String>();
			for (String t : types) {
				if (!t.startsWith("@")) {
					if (!out.contains(t)) {
						out.add(t);
					}
					continue;
				}
				int colon = t.indexOf(':');
				String registry = t.substring(1, colon);
				Object id = lookup(frame, t.substring(colon + 1));
				List<String> picked;
				if ("entity".equals(registry)) {
					picked = id instanceof String ? entity((String) id) : fallback("entity");
				} else if ("block".equals(registry) || "block_entity".equals(registry)) {
					picked = id instanceof String ? block((String) id) : fallback("block");
				} else {
					picked = id instanceof String ? dispatched(registry, normalize((String) id)) : Collections.<String>emptyList();
					if (picked.isEmpty()) {
						picked = "item".equals(registry) ? fallback("item") : holding(schema.entry(registry, "%unknown"));
					}
				}
				for (String p : picked) {
					if (!p.startsWith("@") && !out.contains(p)) {
						out.add(p);
					}
				}
			}
			return out;
		}

		/** A key path ({@code id}, {@code %parent.id}, {@code BlockState.Name}) read from a frame's values. */
		private static Object lookup(NbtScanner.Frame frame, String path) {
			if (frame == null) {
				return null;
			}
			Object at = null;
			Map<String, Object> map = frame.entries;
			NbtScanner.Frame f = frame;
			for (String part : path.split("\\.")) {
				if ("%parent".equals(part)) {
					f = f == null ? null : f.parent;
					while (f != null && f.kind != NbtScanner.COMPOUND) {
						f = f.parent;
					}
					map = f == null ? null : f.entries;
					continue;
				}
				if (map == null) {
					return null;
				}
				at = map.get(part);
				map = at instanceof Map ? castMap(at) : null;
			}
			return at;
		}

		@SuppressWarnings("unchecked")
		private static Map<String, Object> castMap(Object o) {
			return (Map<String, Object>) o;
		}

		private List<String> elements(List<String> types, NbtScanner.Frame frame) {
			List<String> out = new ArrayList<String>();
			for (String t : types) {
				if (t.startsWith("[")) {
					out.add(t.substring(1));
				}
			}
			return resolve(out, frame);
		}

		/** Only the types a frame of this kind can be (a compound frame: compounds). */
		private static List<String> filter(List<String> types, int kind) {
			List<String> out = new ArrayList<String>();
			for (String t : types) {
				boolean compound = t.startsWith("{") || t.startsWith("@");
				boolean list = t.startsWith("[");
				if (kind == NbtScanner.COMPOUND ? compound : kind == NbtScanner.LIST && list) {
					out.add(t);
				}
			}
			return out;
		}

		/** What a registry's table gives an id in this version, or nothing. */
		private List<String> dispatched(String registry, String id) {
			return id == null ? Collections.<String>emptyList() : holding(schema.entry(registry, stripNamespace(id)));
		}

		private static List<String> anyVersion(List<NbtSchema.Variant> variants) {
			List<String> out = new ArrayList<String>(2);
			for (NbtSchema.Variant v : variants) {
				if (v.until == null && !out.contains(v.spec)) {
					out.add(v.spec);
				}
			}
			return out;
		}

		private List<String> holding(List<NbtSchema.Variant> variants) {
			if (variants == null) {
				return Collections.emptyList();
			}
			List<String> out = new ArrayList<String>(2);
			for (NbtSchema.Variant v : variants) {
				if (v.holds(version) && !out.contains(v.spec)) {
					out.add(v.spec);
				}
			}
			return out;
		}

		// ---------------------------------------------------------------- suggestions

		private List<Suggestion> keys(Fields fields, NbtScanner.Frame frame) {
			String prefix = ctx.typed;
			Set<String> present = present(frame);
			int start = ctx.tokenStart >= 0 ? ctx.tokenStart : cursor;
			int end = extend(cursor, ':');
			List<Suggestion> out = new ArrayList<Suggestion>();
			for (Map.Entry<String, List<String>> e : fields.types.entrySet()) {
				String key = e.getKey();
				if (present.contains(key) || !matches(key, prefix)) {
					continue;
				}
				out.add(new Suggestion(start, end, quoteKey(key) + ":", labelOf(e.getValue())));
			}
			return sorted(out, prefix);
		}

		/** Like {@link NbtAutocomplete#label}, with an enum shown as its values' type. */
		private String labelOf(List<String> types) {
			if (!types.isEmpty() && types.get(0).startsWith("<")) {
				NbtSchema.EnumDef e = schema.enums.get(types.get(0).substring(1, types.get(0).length() - 1));
				return e == null ? "[any]" : "[" + e.kind + "]";
			}
			return label(types);
		}

		/** Keys already in a compound, except the one being typed at the cursor. */
		private Set<String> present(NbtScanner.Frame frame) {
			Set<String> out = new HashSet<String>();
			for (Map.Entry<String, Integer> e : frame.keyStarts.entrySet()) {
				if (ctx.tokenStart < 0 || e.getValue() != ctx.tokenStart) {
					out.add(e.getKey());
				}
			}
			return out;
		}

		private List<Suggestion> values(List<String> types, String idRegistry) {
			String prefix = ctx.typed;
			int start = ctx.tokenStart >= 0 ? ctx.tokenStart : cursor;
			int end = ctx.quoted ? extendQuoted(cursor) : extend(cursor, (char) 0);
			Map<String, String> options = new LinkedHashMap<String, String>();
			boolean legacy = !NbtVersion.atLeast(version, "1.13");
			for (String t : types) {
				if ("boolean".equals(t)) {
					String label = "[boolean]";
					if (legacy) {
						options.put("1b", label);
						options.put("0b", label);
					} else {
						options.put("true", label);
						options.put("false", label);
					}
				} else if (t.startsWith("<")) {
					NbtSchema.EnumDef e = schema.enums.get(t.substring(1, t.length() - 1));
					if (e == null) {
						continue;
					}
					String label = "[" + e.kind + "]";
					for (String v : holding(e.values)) {
						options.put(literal(v, e.kind), label);
					}
				} else if ("string".equals(t) && "entity".equals(idRegistry)) {
					for (String id : entityIds(legacy)) {
						options.put(id, "[string]");
					}
				}
			}
			List<Suggestion> out = new ArrayList<Suggestion>();
			for (Map.Entry<String, String> o : options.entrySet()) {
				String bare = unquote(o.getKey());
				if (matches(bare, prefix) || matches(stripNamespace(bare), prefix)) {
					out.add(new Suggestion(start, end, o.getKey(), o.getValue()));
				}
			}
			return sorted(out, prefix);
		}

		/** Entity ids for an {@code id} tag: 1.8-1.10's names before 1.11, namespaced ids after. */
		private List<String> entityIds(boolean legacy) {
			List<String> out = new ArrayList<String>();
			if (!NbtVersion.atLeast(version, "1.11")) {
				for (String name : schema.legacyEntities.keySet()) {
					if (!"Mob".equals(name) && !"Monster".equals(name)) { // i18n-ignore (entity names)
						out.add(name);
					}
				}
				Collections.sort(out);
				return out;
			}
			Map<String, List<NbtSchema.Variant>> table = schema.dispatch.get("entity");
			if (table != null) {
				for (Map.Entry<String, List<NbtSchema.Variant>> e : table.entrySet()) {
					if (!e.getKey().startsWith("%") && !holding(e.getValue()).isEmpty()) {
						out.add("\"minecraft:" + e.getKey() + "\"");
					}
				}
			}
			return out;
		}

		/** The end of the token at the cursor, past an unquoted rest of it and one {@code stop} after it. */
		private int extend(int from, char stop) {
			int end = from;
			while (end < input.length() && isPlain(input.charAt(end))) {
				end++;
			}
			if (stop != 0 && end < input.length() && input.charAt(end) == stop) {
				end++;
			}
			return end;
		}

		/** In a quoted value: through its closing quote, if it has one. */
		private int extendQuoted(int from) {
			char quote = input.charAt(ctx.tokenStart);
			boolean escape = false;
			for (int i = from; i < input.length(); i++) {
				char c = input.charAt(i);
				if (escape) {
					escape = false;
				} else if (c == '\\') {
					escape = true;
				} else if (c == quote) {
					return i + 1;
				}
			}
			return from;
		}
	}

	/** The fields a compound has here, and which of them name the id that picks the rest. */
	private static final class Fields {
		final Map<String, List<String>> types = new LinkedHashMap<String, List<String>>();
		/** key → registry: the key's value is an id of that registry ({@code id} → entity). */
		final Map<String, String> idKeys = new LinkedHashMap<String, String>();
	}

	// ---------------------------------------------------------------- text helpers

	/** "[int]", "[compound]", "[list]"… for the first type. */
	static String label(List<String> types) {
		if (types.isEmpty()) {
			return "[any]";
		}
		String t = types.get(0);
		if (t.startsWith("{") || t.startsWith("@")) {
			return "[compound]";
		}
		if (t.startsWith("[")) {
			return "[list]";
		}
		if (t.startsWith("<")) {
			return "[enum]";
		}
		if (t.endsWith("[]")) {
			return "[" + t.substring(0, t.length() - 2) + " array]";
		}
		return "[" + t + "]";
	}

	/** An enum value as SNBT: numbers with their type's suffix, strings quoted when they must be. */
	static String literal(String v, String kind) {
		if (!v.isEmpty() && Character.isLetter(v.charAt(v.length() - 1)) && (v.charAt(0) == '-' || Character.isDigit(v.charAt(0)))) {
			// Already typed (a "1b" literal of the schema).
			return v;
		}
		switch (kind) {
			case "byte":
				return v + "b";
			case "short":
				return v + "s";
			case "long":
				return v + "L";
			case "float":
				return v + "f";
			case "double":
				return v + "d";
			case "string":
				return quoteValue(v);
			default:
				return v;
		}
	}

	private static boolean isPlain(char c) {
		return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-' || c == '.' || c == '+';
	}

	private static boolean plain(String s) {
		if (s.isEmpty()) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			if (!isPlain(s.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	static String quoteKey(String key) {
		return plain(key) ? key : "\"" + key.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	/** Words like {@code true} stay strings only in quotes; so do numbers and anything with other characters. */
	static String quoteValue(String v) {
		boolean safe = plain(v) && !"true".equals(v) && !"false".equals(v) && !Character.isDigit(v.charAt(0)) && v.charAt(0) != '-' && v.charAt(0) != '.';
		return safe ? v : "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	private static String unquote(String s) {
		return s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"' ? s.substring(1, s.length() - 1) : s;
	}

	private static boolean matches(String candidate, String prefix) {
		return candidate.regionMatches(true, 0, prefix, 0, prefix.length());
	}

	/** Prefix matches, case-insensitively by name; at most {@link #LIMIT}. */
	private static List<Suggestion> sorted(List<Suggestion> out, final String prefix) {
		Collections.sort(out, new Comparator<Suggestion>() {
			@Override
			public int compare(Suggestion a, Suggestion b) {
				int c = unquote(a.text).compareToIgnoreCase(unquote(b.text));
				return c != 0 ? c : a.text.compareTo(b.text);
			}
		});
		return out.size() > LIMIT ? new ArrayList<Suggestion>(out.subList(0, LIMIT)) : out;
	}

	/** A command word without its namespace ({@code minecraft:give} → {@code give}). */
	static String command(String word) {
		return stripNamespace(word.toLowerCase(Locale.ROOT));
	}

	/** An id as the tables have it: no {@code minecraft:}, no block states, lower case. */
	static String normalize(String id) {
		String s = id.trim();
		int bracket = indexOfAny(s, "[{");
		if (bracket >= 0) {
			s = s.substring(0, bracket);
		}
		if (s.length() >= 2 && (s.charAt(0) == '"' || s.charAt(0) == '\'')) {
			s = s.substring(1, s.length() - 1);
		}
		return stripNamespace(s).toLowerCase(Locale.ROOT);
	}

	static String stripNamespace(String id) {
		return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
	}

	private static String strip(String word) {
		return word == null ? "" : stripNamespace(word.toLowerCase(Locale.ROOT));
	}

	private static String word(List<String> words, int i) {
		return i >= 0 && i < words.size() ? words.get(i) : null;
	}

	private static int indexOfAny(String s, String chars) {
		for (int i = 0; i < s.length(); i++) {
			if (chars.indexOf(s.charAt(i)) >= 0) {
				return i;
			}
		}
		return -1;
	}

	/** An NBT path's parts, split at dots outside quotes and brackets. */
	static List<String> splitPath(String path) {
		List<String> out = new ArrayList<String>();
		StringBuilder part = new StringBuilder();
		int depth = 0;
		char quote = 0;
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			if (quote != 0) {
				if (c == '\\' && i + 1 < path.length()) {
					part.append(c).append(path.charAt(++i));
					continue;
				}
				if (c == quote) {
					quote = 0;
				}
			} else if (c == '"' || c == '\'') {
				quote = c;
			} else if (c == '[' || c == '{') {
				depth++;
			} else if (c == ']' || c == '}') {
				depth--;
			} else if (c == '.' && depth == 0) {
				out.add(part.toString());
				part.setLength(0);
				continue;
			}
			part.append(c);
		}
		out.add(part.toString());
		return out;
	}
}
