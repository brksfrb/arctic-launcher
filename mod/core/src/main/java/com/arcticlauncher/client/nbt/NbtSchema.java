package com.arcticlauncher.client.nbt;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The vanilla NBT shapes NBT Autocomplete knows: compounds and their tags, enums and the id tables
 * (entity, block, item, data component) that pick a compound. Built by mod/tools/nbtschema from
 * vanilla-mcdoc; read on the first NBT completion only, so nobody who never types one pays for it.
 */
public final class NbtSchema {
	static final String RESOURCE = "/assets/arctic/nbt/schema.json";

	/** A type that holds from {@code since} (inclusive) until {@code until} (exclusive); null bounds are open. */
	static final class Variant {
		final String spec;
		final int[] since;
		final int[] until;

		Variant(String spec, int[] since, int[] until) {
			this.spec = spec;
			this.since = since;
			this.until = until;
		}

		boolean holds(int[] version) {
			return (since == null || NbtVersion.compare(version, since) >= 0) && (until == null || NbtVersion.compare(version, until) < 0);
		}
	}

	static final class Struct {
		final List<Variant> spreads;
		final Map<String, List<Variant>> fields;
		/** Its keys are this registry's ids (a data component map), or null. */
		final String keyRegistry;

		Struct(List<Variant> spreads, Map<String, List<Variant>> fields, String keyRegistry) {
			this.spreads = spreads;
			this.fields = fields;
			this.keyRegistry = keyRegistry;
		}
	}

	static final class EnumDef {
		/** "string", "byte", "short", "int", "long", "float", "double" or "number". */
		final String kind;
		final List<Variant> values;

		EnumDef(String kind, List<Variant> values) {
			this.kind = kind;
			this.values = values;
		}
	}

	static final NbtSchema EMPTY = new NbtSchema(Collections.<String, Struct>emptyMap(), Collections.<String, EnumDef>emptyMap(),
			Collections.<String, Map<String, List<Variant>>>emptyMap(), Collections.<String, String>emptyMap(),
			Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap());

	final Map<String, Struct> structs;
	final Map<String, EnumDef> enums;
	final Map<String, Map<String, List<Variant>>> dispatch;
	final Map<String, String> legacyEntities;
	final Map<String, String> legacyBlocks;
	final Map<String, String> legacyItems;

	private NbtSchema(Map<String, Struct> structs, Map<String, EnumDef> enums, Map<String, Map<String, List<Variant>>> dispatch,
			Map<String, String> legacyEntities, Map<String, String> legacyBlocks, Map<String, String> legacyItems) {
		this.structs = structs;
		this.enums = enums;
		this.dispatch = dispatch;
		this.legacyEntities = legacyEntities;
		this.legacyBlocks = legacyBlocks;
		this.legacyItems = legacyItems;
	}

	/** Loaded once, on first use (the holder class isn't initialised before). */
	private static final class Holder {
		static final NbtSchema SCHEMA = loadBundled();
	}

	public static NbtSchema get() {
		return Holder.SCHEMA;
	}

	static NbtSchema loadBundled() {
		try (InputStream in = NbtSchema.class.getResourceAsStream(RESOURCE)) {
			if (in == null) {
				return EMPTY;
			}
			return parse(new InputStreamReader(in, StandardCharsets.UTF_8));
		} catch (Exception | LinkageError e) {
			// A broken resource costs the feature, never the game.
			return EMPTY;
		}
	}

	static NbtSchema parse(Reader reader) {
		JsonObject root = new JsonParser().parse(reader).getAsJsonObject();
		Map<String, Struct> structs = new HashMap<String, Struct>();
		for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("structs").entrySet()) {
			JsonObject o = e.getValue().getAsJsonObject();
			List<Variant> spreads = o.has("s") ? variantsOfList(o.getAsJsonArray("s")) : Collections.<Variant>emptyList();
			Map<String, List<Variant>> fields = new LinkedHashMap<String, List<Variant>>();
			if (o.has("f")) {
				for (Map.Entry<String, JsonElement> f : o.getAsJsonObject("f").entrySet()) {
					fields.put(f.getKey(), variants(f.getValue()));
				}
			}
			String k = o.has("k") ? o.get("k").getAsString().substring(1) : null;
			structs.put(e.getKey(), new Struct(spreads, fields, k));
		}
		Map<String, EnumDef> enums = new HashMap<String, EnumDef>();
		for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("enums").entrySet()) {
			JsonObject o = e.getValue().getAsJsonObject();
			enums.put(e.getKey(), new EnumDef(o.get("t").getAsString(), variantsOfList(o.getAsJsonArray("v"))));
		}
		Map<String, Map<String, List<Variant>>> dispatch = new HashMap<String, Map<String, List<Variant>>>();
		for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("dispatch").entrySet()) {
			Map<String, List<Variant>> table = new LinkedHashMap<String, List<Variant>>();
			for (Map.Entry<String, JsonElement> id : e.getValue().getAsJsonObject().entrySet()) {
				table.put(id.getKey(), variants(id.getValue()));
			}
			dispatch.put(e.getKey(), table);
		}
		return new NbtSchema(structs, enums, dispatch, names(root, "legacyEntities"), names(root, "legacyBlocks"), names(root, "legacyItems"));
	}

	private static Map<String, String> names(JsonObject root, String key) {
		Map<String, String> out = new HashMap<String, String>();
		if (root.has(key)) {
			for (Map.Entry<String, JsonElement> e : root.getAsJsonObject(key).entrySet()) {
				out.put(e.getKey(), e.getValue().getAsString());
			}
		}
		return out;
	}

	/** A spec: "int", or [[spec, since, until], ...]. */
	private static List<Variant> variants(JsonElement e) {
		if (e.isJsonPrimitive()) {
			return Collections.singletonList(new Variant(e.getAsString(), null, null));
		}
		return variantsOfList(e.getAsJsonArray());
	}

	/** A list whose items are a spec string or a [spec, since, until] triple. */
	private static List<Variant> variantsOfList(JsonArray a) {
		List<Variant> out = new ArrayList<Variant>(a.size());
		for (JsonElement v : a) {
			if (v.isJsonPrimitive()) {
				out.add(new Variant(v.getAsString(), null, null));
			} else {
				JsonArray t = v.getAsJsonArray();
				out.add(new Variant(t.get(0).getAsString(), version(t.get(1)), version(t.get(2))));
			}
		}
		return out;
	}

	private static int[] version(JsonElement e) {
		return e == null || e.isJsonNull() ? null : NbtVersion.parse(e.getAsString());
	}

	/** The variants of an id's entry in a registry's table, or null when the table has no such id. */
	List<Variant> entry(String registry, String id) {
		Map<String, List<Variant>> table = dispatch.get(registry);
		return table == null ? null : table.get(id);
	}
}
