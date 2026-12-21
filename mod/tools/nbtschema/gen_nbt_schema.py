"""Build the NBT Autocomplete schema (mod/core/.../assets/arctic/nbt/schema.json) from vanilla-mcdoc.

Usage (from anywhere):
    python mod/tools/nbtschema/gen_nbt_schema.py --mcdoc PATH/TO/vanilla-mcdoc [--out FILE] [--check]
    python mod/tools/nbtschema/gen_nbt_schema.py --fetch [REF] [--out FILE]

vanilla-mcdoc (https://github.com/SpyglassMC/vanilla-mcdoc, MIT) describes every vanilla NBT and data
format in the mcdoc language, with `#[since]` / `#[until]` version marks. This script reads the part the
in-game autocomplete needs (entities, block entities, items: legacy `tag` and 1.20.5+ data components),
follows every type they use, and writes it as compact JSON. Things before 1.13 that mcdoc never described
(1.8-1.12 tags and entity names) come from legacy.json next to this script.

`--fetch` clones vanilla-mcdoc into a temporary folder under $TMPDIR (deleted afterwards) and builds from it; REF picks a
commit or branch (the bundled schema's commit is in its "source"). `--check` exits 1 if the output would differ from the file on disk.

The output (format 1), read by com.arcticlauncher.client.nbt.NbtSchema:
    structs:  name -> {"s": [spread, ...], "f": {key: spec}, "k": "@registry"}
    enums:    name -> {"t": kind, "v": [value | [value, since, until], ...]}
    dispatch: registry -> {id: spec}
    legacyEntities: legacy name (1.8-1.10) -> modern id
A spec is a string, or a list of [string, since, until] variants (since inclusive, until exclusive):
    byte short int long float double boolean string any byte[] int[] long[]
    [spec        list of spec           {Name}   compound      <Name>   enum
    @registry:key   the type the registry gives the id found at key (a sibling field; "%parent." goes up,
                    "%key" is the field's own name)
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent.parent
OUT = MOD / "core" / "src" / "main" / "resources" / "assets" / "arctic" / "nbt" / "schema.json"
REPO = "https://github.com/SpyglassMC/vanilla-mcdoc"

# The registries the autocomplete walks; a dispatch into any other one is "any".
REGISTRIES = {"entity", "block", "block_entity", "item", "data_component"}
PRIMS = {"byte", "short", "int", "long", "float", "double", "boolean", "string", "any"}

TOKEN = re.compile(
    r"""(?P<ws>\s+)|(?P<comment>//[^\n]*)|(?P<str>"(?:[^"\\]|\\.)*")|(?P<num>-?\d+(?:\.\d+)?[bBsSlLfFdD]?(?![A-Za-z_]))"""
    r"""|(?P<ident>[A-Za-z_%][A-Za-z0-9_]*)|(?P<punct>\.\.\.|\.\.|::|[{}\[\]()<>,:|=@?.#!*+/-])"""
)


class ParseError(Exception):
    pass


def tokenize(text):
    out = []
    pos = 0
    while pos < len(text):
        m = TOKEN.match(text, pos)
        if not m:
            # A character outside mcdoc's syntax (non-ASCII names in parts never read): kept as punctuation.
            out.append(("punct", text[pos]))
            pos += 1
            continue
        pos = m.end()
        kind = m.lastgroup
        if kind in ("ws", "comment"):
            continue
        out.append((kind, m.group()))
    out.append(("eof", ""))
    return out


# ---------------------------------------------------------------- the mcdoc subset, as plain tuples
# ("prim", name) ("array", "int[]") ("list", T) ("struct", name|None, entries) ("enum", kind, name|None, values)
# ("ref", path, args) ("dispatch", registry, keypath|None, static keys|None) ("union", [(T, attrs)]) ("lit", value)
# struct entries: ("field", key, T, attrs) ("spread", T, attrs) ("dyn", keyT, T, attrs)


class Parser:
    def __init__(self, tokens):
        self.t = tokens
        self.i = 0

    def peek(self, k=0):
        return self.t[min(self.i + k, len(self.t) - 1)]

    def val(self, k=0):
        return self.peek(k)[1]

    def take(self, expect=None):
        tok = self.t[self.i]
        if expect is not None and tok[1] != expect:
            raise ParseError(f"expected {expect!r}, got {tok[1]!r} (token {self.i})")
        self.i += 1
        return tok[1]

    def accept(self, v):
        if self.val() == v:
            self.i += 1
            return True
        return False

    def attrs(self):
        out = {}
        while self.val() == "#" and self.val(1) == "[":
            self.i += 2
            start = self.i
            depth = 1
            while depth:
                v = self.take()
                if v in ("[", "(", "{"):
                    depth += 1
                elif v in ("]", ")", "}"):
                    depth -= 1
                elif v == "" and self.peek()[0] == "eof":
                    raise ParseError("unclosed attribute")
            body = self.t[start:self.i - 1]
            if len(body) == 3 and body[0][1] in ("since", "until") and body[1][1] == "=" and body[2][0] == "str":
                out[body[0][1]] = json.loads(body[2][1])
            elif body and body[0][1] == "canonical":
                out["canonical"] = True
        return out

    def skip_range(self):
        while self.accept("@"):
            # 3 | 0.. | ..5 | 0<.. | 0.01..4 | 1..99
            while self.peek()[0] == "num" or self.val() in ("..", "<"):
                self.take()

    def type(self):
        attrs = self.attrs()
        t = self.primary()
        self.skip_range()
        while self.val() == "[":
            if self.val(1) == "]":
                # `int @ 0..8 []`: an array of ranged numbers.
                self.take()
                self.take()
                t = ("array", t[1] + "[]") if t[0] == "prim" and t[1] in ("byte", "int", "long") else ("list", t)
            else:
                # Indexing a type (`minecraft:environment_attribute[[attribute]][value]`): not followed.
                self.skip_balanced()
                t = ("prim", "any")
            self.skip_range()
        if attrs:
            return ("attrd", t, attrs)
        return t

    def skip_balanced(self):
        depth = 0
        while True:
            v = self.take()
            if v in ("[", "(", "{", "<"):
                depth += 1
            elif v in ("]", ")", "}", ">"):
                depth -= 1
            if depth <= 0 or self.peek()[0] == "eof":
                return

    def keypath(self):
        parts = []
        while self.val() not in ("]",):
            parts.append(self.take())
        return "".join(parts)

    def primary(self):
        v = self.val()
        kind = self.peek()[0]
        if v == "(":
            self.take()
            variants = []
            while not self.accept(")"):
                variants.append(self.type())
                if not self.accept("|"):
                    self.take(")")
                    break
            return ("union", variants)
        if v == "[":
            self.take()
            inner = self.type()
            while self.accept(","):
                # A tuple ([float, float, float]): a list of its first type.
                if self.val() != "]":
                    self.type()
            self.take("]")
            return ("list", inner)
        if v == "struct":
            self.take()
            name = None
            if self.peek()[0] == "ident" and self.val() != "{":
                name = self.take()
            return ("struct", name, self.struct_body())
        if v == "enum":
            self.take()
            self.take("(")
            ek = self.take()
            self.take(")")
            name = None
            if self.peek()[0] == "ident":
                name = self.take()
            return ("enum", ek, name, self.enum_body())
        if kind == "str":
            self.take()
            return ("lit", json.loads(v))
        if kind == "num" or v in ("true", "false"):
            self.take()
            return ("lit", v)
        if kind == "ident" and self.val(1) == ":" and self.peek(2)[0] == "ident":
            ns = self.take()
            self.take(":")
            reg = self.take()
            while self.val() == "/":
                reg += self.take() + self.take()
            self.take("[")
            if self.accept("["):
                key = self.keypath()
                self.take("]")
                self.take("]")
                if self.val() == "<":
                    self.skip_balanced()
                return ("dispatch", f"{ns}:{reg}", key, None)
            keys = []
            while not self.accept("]"):
                keys.append(self.keypath_static())
                self.accept(",")
            return ("dispatch", f"{ns}:{reg}", None, keys)
        if v in PRIMS:
            self.take()
            if v in ("byte", "int", "long") and self.val() == "[" and self.val(1) == "]":
                self.take()
                self.take()
                self.skip_range()
                return ("array", v + "[]")
            return ("prim", v)
        if v == "::" or kind == "ident":
            path = []
            if self.accept("::"):
                path.append("")
            path.append(self.take())
            while self.accept("::"):
                path.append(self.take())
            args = []
            if self.accept("<"):
                while not self.accept(">"):
                    args.append(self.type())
                    self.accept(",")
            return ("ref", path, args)
        raise ParseError(f"unexpected {v!r} in a type")

    def keypath_static(self):
        parts = []
        while self.val() not in (",", "]"):
            tok = self.peek()
            self.take()
            parts.append(json.loads(tok[1]) if tok[0] == "str" else tok[1])
        return "".join(parts)

    def struct_body(self):
        self.take("{")
        entries = []
        while not self.accept("}"):
            attrs = self.attrs()
            if self.accept("..."):
                entries.append(("spread", self.type(), attrs))
            elif self.accept("["):
                key = self.type()
                self.take("]")
                self.accept("?")
                self.take(":")
                entries.append(("dyn", key, self.type(), attrs))
            else:
                tok = self.peek()
                key = json.loads(tok[1]) if tok[0] == "str" else tok[1]
                self.take()
                self.accept("?")
                self.take(":")
                entries.append(("field", key, self.type(), attrs))
            if not self.accept(","):
                self.take("}")
                break
        return entries

    def enum_body(self):
        self.take("{")
        values = []
        while not self.accept("}"):
            attrs = self.attrs()
            self.take()  # the constant's name
            self.take("=")
            tok = self.take()
            values.append((json.loads(tok) if tok.startswith('"') else tok, attrs))
            if not self.accept(","):
                self.take("}")
                break
        return values

    def file(self):
        decls = []
        while self.peek()[0] != "eof":
            start = self.i
            try:
                attrs = self.attrs()
                kw = self.take()
                if kw == "use":
                    path = []
                    if self.accept("::"):
                        path.append("")
                    path.append(self.take())
                    while self.accept("::"):
                        path.append(self.take())
                    alias = path[-1]
                    if self.accept("as"):
                        alias = self.take()
                    decls.append(("use", alias, path))
                elif kw == "struct":
                    name = self.take()
                    decls.append(("def", name, ("struct", name, self.struct_body()), [], attrs))
                elif kw == "enum":
                    self.take("(")
                    ek = self.take()
                    self.take(")")
                    name = self.take()
                    decls.append(("def", name, ("enum", ek, name, self.enum_body()), [], attrs))
                elif kw == "type":
                    name = self.take()
                    params = []
                    if self.accept("<"):
                        while not self.accept(">"):
                            params.append(self.take())
                            self.accept(",")
                    self.take("=")
                    decls.append(("def", name, self.type(), params, attrs))
                elif kw == "dispatch":
                    ns = self.take()
                    self.take(":")
                    reg = self.take()
                    while self.val() == "/":
                        reg += self.take() + self.take()
                    self.take("[")
                    keys = []
                    while not self.accept("]"):
                        keys.append(self.keypath_static())
                        self.accept(",")
                    params = []
                    if self.accept("<"):
                        while not self.accept(">"):
                            params.append(self.take())
                            self.accept(",")
                    self.take("to")
                    decls.append(("dispatch", f"{ns}:{reg}", keys, self.type(), attrs, params))
                else:
                    raise ParseError(f"unknown declaration {kw!r}")
            except ParseError as e:
                # Skip to the next top-level keyword; report so a new syntax is noticed.
                decls.append(("error", str(e)))
                self.i = max(self.i, start + 1)
                while self.peek()[0] != "eof" and not (self.val() in ("use", "struct", "enum", "type", "dispatch") and self.t[self.i - 1][1] in ("}", ")", "]") or self.peek()[0] == "ident" and self.val() in ("use", "dispatch")):
                    self.i += 1
        return decls


def inline_named(t):
    """Every named struct or enum inside a type (itself included)."""
    out = []
    todo = [t]
    while todo:
        x = todo.pop()
        if not isinstance(x, tuple) or not x:
            continue
        if x[0] == "struct":
            if x[1]:
                out.append(x)
            for e in x[2]:
                todo.extend(p for p in e[1:] if isinstance(p, tuple))
        elif x[0] == "enum":
            if x[2]:
                out.append(x)
        elif x[0] == "attrd" or x[0] == "list":
            todo.append(x[1])
        elif x[0] == "union":
            todo.extend(x[1])
        elif x[0] == "ref":
            todo.extend(x[2])
    return out


# ---------------------------------------------------------------- versions

def vkey(v):
    return tuple(int(x) for x in v.split("."))


def merge_range(a, b):
    """The overlap of two [since, until) ranges (None = open)."""
    since = max((x for x in (a[0], b[0]) if x), key=vkey, default=None)
    until = min((x for x in (a[1], b[1]) if x), key=vkey, default=None)
    if since and until and vkey(since) >= vkey(until):
        return None
    return (since, until)


# ---------------------------------------------------------------- compiling

class Compiler:
    def __init__(self, root: Path):
        self.modules = {}  # "::java::world::entity" -> {"defs": {}, "uses": {}}
        self.dispatch = {}  # registry -> [(keys, type, attrs, module)]
        self.errors = []
        for f in sorted((root / "java").rglob("*.mcdoc")):
            rel = f.relative_to(root).with_suffix("")
            parts = list(rel.parts)
            if parts[-1] == "mod":
                parts = parts[:-1]
            module = "::" + "::".join(parts)
            m = self.modules.setdefault(module, {"defs": {}, "uses": {}})
            try:
                decls = Parser(tokenize(f.read_text(encoding="utf-8"))).file()
            except ParseError as e:
                self.errors.append(f"{rel}: {e}")
                continue
            for d in decls:
                # Named structs and enums written inline (`dispatch ... to struct Horse {...}`) are names
                # of the module too.
                for t in (d[2],) if d[0] == "def" else (d[3],) if d[0] == "dispatch" else ():
                    for named in inline_named(t):
                        m["defs"].setdefault(named[2] if named[0] == "enum" else named[1], (named, [], module))
            for d in decls:
                if d[0] == "use":
                    m["uses"][d[1]] = d[2]
                elif d[0] == "def":
                    m["defs"][d[1]] = (d[2], d[3], module)
                elif d[0] == "dispatch":
                    self.dispatch.setdefault(d[1], []).append((d[2], d[3], d[4], module, d[5]))
                elif d[0] == "error":
                    self.errors.append(f"{rel}: {d[1]}")
        self.structs = {}
        self.enums = {}
        self.memo = {}
        self.names = set()
        self.wanted = []
        self.done_regs = set()

    # -- names
    def lookup(self, path, module):
        if path[0] == "":
            mod = "::" + "::".join(path[1:-1])
            return self._def(mod, path[-1])
        if path[0] == "super":
            mod = module
            rest = list(path)
            while rest and rest[0] == "super":
                mod = mod.rsplit("::", 1)[0]
                rest = rest[1:]
            return self.lookup([""] + mod.split("::")[1:] + rest, module) if len(rest) > 0 else None
        if len(path) == 1:
            m = self.modules.get(module, {})
            if path[0] in m.get("defs", {}):
                return m["defs"][path[0]]
            if path[0] in m.get("uses", {}):
                return self.lookup(m["uses"][path[0]], module)
            return None
        return self.lookup([""] + module.split("::")[1:] + path, module)

    def _def(self, mod, name):
        m = self.modules.get(mod)
        if m and name in m["defs"]:
            return m["defs"][name]
        # `use ::a::b` of a module member re-exported by a file module named like its parent.
        return None

    def unique(self, hint):
        base = re.sub(r"[^A-Za-z0-9_.]", "", hint) or "T"
        name = base
        n = 2
        while name in self.names:
            name = f"{base}{n}"
            n += 1
        self.names.add(name)
        return name

    # -- types to specs
    def spec(self, t, module, env, hint):
        """A spec string, or a list of [spec, since, until] variants."""
        kind = t[0]
        if kind == "attrd":
            inner = self.spec(t[1], module, env, hint)
            rng = (t[2].get("since"), t[2].get("until"))
            return self.versioned(inner, rng)
        if kind == "prim":
            return t[1]
        if kind == "array":
            return t[1]
        if kind == "lit":
            return self.literal_enum([(t[1], {})], hint)
        if kind == "list":
            return "[" + self.single(self.spec(t[1], module, env, hint + "Entry"))
        if kind == "struct":
            return "{" + self.struct(t, module, env, hint) + "}"
        if kind == "enum":
            return "<" + self.enum(t, t[2] or hint) + ">"
        if kind == "union":
            lits = [v for v in t[1] if self.strip(v)[0] == "lit"]
            if lits and len(lits) == len(t[1]):
                return self.literal_enum([(self.strip(v)[1], v[2] if v[0] == "attrd" else {}) for v in t[1]], hint)
            out = []
            for v in t[1]:
                s = self.spec(v, module, env, hint)
                out.extend(s if isinstance(s, list) else [[s, None, None]])
            return self.simplify(self.join_compounds(out, hint))
        if kind == "dispatch":
            reg = t[1].split(":", 1)[1] if t[1].startswith("minecraft:") else None
            if reg not in REGISTRIES:
                return "any"
            self.want(reg)
            if t[2] is not None:
                return f"@{reg}:{t[2]}"
            # A fixed entry, like minecraft:block[chest].
            specs = [self.table_entry(reg, k) for k in t[3]]
            specs = [s for s in specs if s]
            return specs[0] if specs else "any"
        if kind == "ref":
            path, args = t[1], t[2]
            if len(path) == 1 and path[0] in env:
                return env[path[0]]
            d = self.lookup(path, module)
            if d is None:
                return "any"
            body, params, dmod = d
            argspecs = tuple(json.dumps(self.spec(a, module, env, hint)) for a in args)
            key = (id(body), argspecs)
            if key in self.memo:
                return self.memo[key]
            name = path[-1] if not args else hint
            if body[0] == "struct":
                # Memoised on the struct itself, so a struct named inline and referenced is one compound.
                return "{" + self.struct(body, dmod, dict(zip(params, (json.loads(a) for a in argspecs))), name) + "}"
            self.memo[key] = "any"  # cycles through aliases
            out = self.spec(body, dmod, dict(zip(params, (json.loads(a) for a in argspecs))), name)
            self.memo[key] = out
            return out
        return "any"

    def join_compounds(self, variants, hint):
        """Compound variants of one union that hold in the same versions become one compound spreading them
        all (a text component is any of ten shapes: completing inside one offers every shape's keys)."""
        groups = {}
        for spec, since, until in variants:
            if spec.startswith("{"):
                groups.setdefault((since, until), []).append(spec[1:-1])
        out = []
        for spec, since, until in variants:
            names = groups.get((since, until), [])
            if spec.startswith("{") and len(names) > 1:
                if spec[1:-1] != names[0]:
                    continue
                key = ("join",) + tuple(names)
                if key not in self.memo:
                    name = self.unique(hint + "Any")
                    self.structs[name] = {"s": list(names)}
                    self.memo[key] = name
                spec = "{" + self.memo[key] + "}"
            out.append([spec, since, until])
        return out

    @staticmethod
    def strip(t):
        return t[1] if t[0] == "attrd" else t

    def versioned(self, s, rng):
        if rng == (None, None):
            return s
        variants = s if isinstance(s, list) else [[s, None, None]]
        out = []
        for spec, since, until in variants:
            r = merge_range((since, until), rng)
            if r:
                out.append([spec, r[0], r[1]])
        return self.simplify(out) if out else [["any", rng[0], rng[1]]]

    @staticmethod
    def simplify(variants):
        seen = []
        for v in variants:
            if v not in seen:
                seen.append(v)
        if len(seen) == 1 and seen[0][1] is None and seen[0][2] is None:
            return seen[0][0]
        return seen

    @staticmethod
    def single(s):
        """One spec for a place that can't hold variants (list elements): prefer a compound, then the newest."""
        if not isinstance(s, list):
            return s
        for want in ("{", "@", "[", "<"):
            for spec, since, until in s:
                if spec.startswith(want) and until is None:
                    return spec
        for spec, since, until in s:
            if spec.startswith("{"):
                return spec
        newest = [v for v in s if v[2] is None]
        return (newest or s)[0][0]

    def literal_enum(self, values, hint):
        vals = []
        for v, attrs in values:
            rng = (attrs.get("since"), attrs.get("until"))
            vals.append(v if rng == (None, None) else [v, rng[0], rng[1]])
        kind = "string" if all(isinstance(v if not isinstance(v, list) else v[0], str) and not re.fullmatch(r"-?\d.*|true|false", v if not isinstance(v, list) else v[0]) for v in vals) else "number"
        key = json.dumps([kind, vals])
        for name, e in self.enums.items():
            if json.dumps([e["t"], e["v"]]) == key:
                return "<" + name + ">"
        name = self.unique(hint)
        self.enums[name] = {"t": kind, "v": vals}
        return "<" + name + ">"

    def enum(self, t, hint):
        key = ("enum", id(t))
        if key in self.memo:
            return self.memo[key]
        name = self.unique(hint)
        self.memo[key] = name
        vals = []
        for v, attrs in t[3]:
            rng = (attrs.get("since"), attrs.get("until"))
            vals.append(v if rng == (None, None) else [v, rng[0], rng[1]])
        self.enums[name] = {"t": t[1], "v": vals}
        return name

    def struct(self, t, module, env, hint):
        key = ("struct", id(t), json.dumps(env, sort_keys=True))
        if key in self.memo:
            return self.memo[key]
        name = self.unique(t[1] or hint)
        self.memo[key] = name
        out = {}
        self.structs[name] = out
        spreads = []
        fields = {}
        for entry in t[2]:
            if entry[0] == "field":
                _, k, ft, attrs = entry
                rng = (attrs.get("since"), attrs.get("until"))
                s = self.versioned(self.spec(ft, module, env, f"{name}.{k}"), rng)
                if k in fields:
                    old = fields[k] if isinstance(fields[k], list) else [[fields[k], None, None]]
                    new = s if isinstance(s, list) else [[s, None, None]]
                    s = self.simplify(old + new)
                fields[k] = s
            elif entry[0] == "spread":
                _, st, attrs = entry
                rng = (attrs.get("since"), attrs.get("until"))
                s = self.versioned(self.spec(st, module, env, name + "Base"), rng)
                for spec, since, until in (s if isinstance(s, list) else [[s, None, None]]):
                    if spec.startswith("{") or spec.startswith("@"):
                        ref = spec[1:-1] if spec.startswith("{") else spec
                        spreads.append(ref if since is None and until is None else [ref, since, until])
            elif entry[0] == "dyn":
                _, kt, vt, attrs = entry
                vs = self.strip(vt)
                if vs[0] == "dispatch" and vs[2] == "%key":
                    s = self.spec(vt, module, env, name)
                    if isinstance(s, str) and s.startswith("@"):
                        out["k"] = s.split(":", 1)[0]
                    continue
                # Keys from an enum ([EquipmentSlot]: ItemStack): one field per value.
                ks = self.spec(kt, module, env, name + "Key")
                if isinstance(ks, str) and ks.startswith("<") and self.enums[ks[1:-1]]["t"] == "string":
                    value = self.spec(vt, module, env, name + "Value")
                    for v in self.enums[ks[1:-1]]["v"]:
                        k, since, until = (v, None, None) if isinstance(v, str) else v
                        fields.setdefault(k, self.versioned(value, (since, until)))
        if spreads:
            out["s"] = spreads
        if fields:
            out["f"] = fields
        return name

    # -- dispatch tables
    def want(self, reg):
        if reg not in self.done_regs and reg not in self.wanted:
            self.wanted.append(reg)

    def table_entry(self, reg, key):
        for keys, t, attrs, module, params in self.dispatch.get("minecraft:" + reg, []):
            if key in keys:
                return self.spec(("attrd", t, attrs) if attrs else t, module, {p: "any" for p in params}, key.title().replace("_", ""))
        return None

    def tables(self):
        out = {}
        while self.wanted:
            reg = self.wanted.pop(0)
            self.done_regs.add(reg)
            table = {}
            for keys, t, attrs, module, params in self.dispatch.get("minecraft:" + reg, []):
                rng = (attrs.get("since"), attrs.get("until"))
                hint = keys[0].lstrip("%").title().replace("_", "") if len(keys) == 1 else (self.strip(t)[1] if self.strip(t)[0] == "struct" and self.strip(t)[1] else reg.title().replace("_", ""))
                s = self.versioned(self.spec(t, module, {p: "any" for p in params}, hint), rng)
                for k in keys:
                    if k in table:
                        old = table[k] if isinstance(table[k], list) else [[table[k], None, None]]
                        new = s if isinstance(s, list) else [[s, None, None]]
                        table[k] = self.simplify(old + new)
                    else:
                        table[k] = s
            out[reg] = dict(sorted(table.items()))
        return out


def prune(schema):
    """Drop structs and enums nothing reaches (aliases resolved to other names leave some behind)."""
    reached_s, reached_e = set(), set()
    todo = []

    def visit(spec):
        if isinstance(spec, list):
            for v in spec:
                visit(v[0] if isinstance(v, list) else v)
            return
        while spec.startswith("["):
            spec = spec[1:]
        if spec.startswith("{"):
            n = spec[1:-1]
            if n not in reached_s:
                reached_s.add(n)
                todo.append(n)
        elif spec.startswith("<"):
            reached_e.add(spec[1:-1])

    for table in schema["dispatch"].values():
        for s in table.values():
            visit(s)
    while todo:
        st = schema["structs"].get(todo.pop(), {})
        for f in st.get("f", {}).values():
            visit(f)
        for s in st.get("s", []):
            ref = s[0] if isinstance(s, list) else s
            if not ref.startswith("@"):
                visit("{" + ref + "}")
    schema["structs"] = {k: v for k, v in schema["structs"].items() if k in reached_s}
    schema["enums"] = {k: v for k, v in schema["enums"].items() if k in reached_e}


def build(root: Path, source: str):
    c = Compiler(root)
    for reg in ("entity", "block", "item", "data_component"):
        c.want(reg)
    tables = c.tables()
    legacy = json.loads((HERE / "legacy.json").read_text(encoding="utf-8"))
    schema = {
        "format": 1,
        "source": source,
        "license": "Derived from vanilla-mcdoc, MIT License, Copyright (c) 2022 SpyglassMC; legacy.json is Arctic's own",
        "structs": dict(sorted(c.structs.items())),
        "enums": dict(sorted(c.enums.items())),
        "dispatch": tables,
    }
    prune(schema)
    apply_legacy(schema, legacy)
    validate(schema)
    return schema, c.errors


def apply_legacy(schema, legacy):
    """Adds the pre-1.13 tags and names mcdoc doesn't describe (legacy.json)."""
    for name, fields in legacy["fields"].items():
        st = schema["structs"].get(name)
        if st is None:
            raise SystemExit(f"legacy.json: no struct {name!r} in the schema (renamed upstream?)")
        f = st.setdefault("f", {})
        for k, spec in fields.items():
            if k in f:
                old = f[k] if isinstance(f[k], list) else [[f[k], None, None]]
                new = spec if isinstance(spec, list) else [[spec, None, None]]
                f[k] = Compiler.simplify(old + new)
            else:
                f[k] = spec
    # Tags mcdoc has from its first version but that came later than 1.8 (HandItems: 1.9).
    for name, fields in legacy.get("since", {}).items():
        f = schema["structs"].get(name, {}).get("f", {})
        for k, since in fields.items():
            if k not in f:
                raise SystemExit(f"legacy.json since: no {name}.{k} in the schema")
            variants = f[k] if isinstance(f[k], list) else [[f[k], None, None]]
            out = []
            for spec, s0, u0 in variants:
                r = merge_range((s0, u0), (since, None))
                if r:
                    out.append([spec, r[0], r[1]])
            f[k] = out
    for name, st in legacy.get("structs", {}).items():
        schema["structs"][name] = st
    for name, e in legacy.get("enums", {}).items():
        schema["enums"][name] = e
    for reg, table in legacy.get("dispatch", {}).items():
        for k, spec in table.items():
            schema["dispatch"].setdefault(reg, {}).setdefault(k, spec)
    schema["legacyEntities"] = dict(sorted(legacy["entities"].items()))
    schema["legacyBlocks"] = dict(sorted(legacy["blocks"].items()))
    schema["legacyItems"] = dict(sorted(legacy["items"].items()))


def validate(schema):
    """Every {Compound} and <Enum> a spec names exists (a typo in legacy.json fails the build)."""
    bad = []

    def check(spec, where):
        for v in (spec if isinstance(spec, list) else [spec]):
            s = v[0] if isinstance(v, list) else v
            s = s.lstrip("[")
            if s.startswith("{") and s[1:-1] not in schema["structs"]:
                bad.append(f"{where}: {s}")
            if s.startswith("<") and s[1:-1] not in schema["enums"]:
                bad.append(f"{where}: {s}")

    for name, st in schema["structs"].items():
        for k, spec in st.get("f", {}).items():
            check(spec, f"{name}.{k}")
        for sp in st.get("s", []):
            ref = sp[0] if isinstance(sp, list) else sp
            if not ref.startswith("@") and ref not in schema["structs"]:
                bad.append(f"{name} spreads {ref}")
    for reg, table in schema["dispatch"].items():
        for k, spec in table.items():
            check(spec, f"{reg}[{k}]")
    for key, regs in (("legacyEntities", ("entity",)), ("legacyBlocks", ("block", "block_entity")), ("legacyItems", ("item",))):
        for old, new in schema[key].items():
            if not any(new in schema["dispatch"].get(r, {}) for r in regs):
                bad.append(f"{key}: {old} -> {new} is in no table")
    if bad:
        raise SystemExit("unknown names in the schema:\n  " + "\n  ".join(bad))


def fetch(ref, dest: Path):
    subprocess.run(["git", "clone", "-q", REPO, str(dest)], check=True)
    if ref:
        subprocess.run(["git", "-C", str(dest), "checkout", "-q", ref], check=True)
    return dest


def build_at(root: Path):
    sha = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip() or "unknown"
    schema, errors = build(root, f"SpyglassMC/vanilla-mcdoc@{sha}")
    return schema, errors, sha


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--mcdoc", type=Path, help="a vanilla-mcdoc checkout")
    ap.add_argument("--fetch", nargs="?", const="", metavar="REF", help="clone vanilla-mcdoc (at REF) first")
    ap.add_argument("--out", type=Path, default=OUT)
    ap.add_argument("--check", action="store_true", help="exit 1 if the output would change")
    a = ap.parse_args()
    if a.fetch is None and a.mcdoc is None:
        ap.error("--mcdoc or --fetch is needed")
    if a.fetch is not None:
        # A throwaway clone in $TMPDIR, deleted afterwards.
        with tempfile.TemporaryDirectory(prefix="vanilla-mcdoc-") as tmp:
            root = fetch(a.fetch, Path(tmp) / "vanilla-mcdoc")
            schema, errors, sha = build_at(root)
    else:
        schema, errors, sha = build_at(a.mcdoc)
    for e in errors:
        print("skipped:", e, file=sys.stderr)
    text = json.dumps(schema, separators=(",", ":"), ensure_ascii=False) + "\n"
    if a.check:
        same = a.out.exists() and a.out.read_text(encoding="utf-8") == text
        print("schema up to date" if same else f"{a.out} would change")
        sys.exit(0 if same else 1)
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(text, encoding="utf-8")
    n_fields = sum(len(s.get("f", {})) for s in schema["structs"].values())
    print(f"wrote {a.out} ({len(text.encode()) // 1024} KB): {len(schema['structs'])} compounds, {n_fields} fields, "
          f"{len(schema['enums'])} enums, " + ", ".join(f"{len(t)} {r}" for r, t in schema["dispatch"].items())
          + f", {len(schema['legacyEntities'])} legacy entity names")
    if errors:
        print(f"({len(errors)} declarations outside the entity/block/item part were skipped; see above)")


if __name__ == "__main__":
    main()
