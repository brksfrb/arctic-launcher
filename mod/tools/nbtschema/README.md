# NBT Autocomplete schema

`mod/core/src/main/resources/assets/arctic/nbt/schema.json` is what NBT Autocomplete
(`com.arcticlauncher.client.nbt`) knows about vanilla NBT: every entity, block entity and item
(legacy `tag` and 1.20.5+ data components), their nested compounds and lists, types, enums and the
versions each tag exists in. The client reads it on the first NBT completion only.

It is generated, not edited by hand:

```sh
# from a vanilla-mcdoc checkout
python3 mod/tools/nbtschema/gen_nbt_schema.py --mcdoc path/to/vanilla-mcdoc
# or clone one (into $TMPDIR, deleted afterwards); a ref pins the commit
python3 mod/tools/nbtschema/gen_nbt_schema.py --fetch [REF]
# CI-style check that the committed file matches
python3 mod/tools/nbtschema/gen_nbt_schema.py --fetch <commit in schema.json "source"> --check
```

- Source: [SpyglassMC/vanilla-mcdoc](https://github.com/SpyglassMC/vanilla-mcdoc) (MIT, Copyright (c) 2022
  SpyglassMC). The commit used is in the schema's `"source"`. For a new Minecraft version, update to a
  vanilla-mcdoc commit that covers it and rerun; its `#[since]`/`#[until]` marks carry over.
- `legacy.json` (Arctic's own) adds what mcdoc (1.13+) never described: 1.8-1.12 tags, entity names
  like `PigZombie` and `EntityHorse`, old block and item ids, and tags mcdoc lists from its first version
  that came after 1.8 (`"since"`). Every name in it is checked against the generated schema.
- The generator reads a subset of mcdoc (structs, enums, unions, spreads, generics, dispatch tables and
  version attributes) and follows only what the entity, block, item and data component tables reach.
  Declarations it can't read are listed as `skipped:` (none of them are in that part today).

Format (1): `structs` name → `{"s": spreads, "f": {tag: spec}, "k": "@registry"}`, `enums`, `dispatch`
registry → id → spec, `legacyEntities`/`legacyBlocks`/`legacyItems`. A spec is a type (`int`,
`[float` = list of float, `{Name}` = compound, `<Name>` = enum, `@entity:id` = picked by the `id` tag)
or a list of `[spec, since, until]` variants. See the generator's docstring.
