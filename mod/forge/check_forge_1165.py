"""Check the built Forge 1.16.5 jar's mixin hooks against Forge 36.2.34 bytecode.

Usage (JDK on JAVA_HOME):  python mod/forge/check_forge_1165.py [jar]
Default jar: mod/dist/arctic-forge-1.16.5.jar
Run after build_forge_1165.py. Exit code 1 on any problem.

Forge 1.16.5 recompiles patched classes, so vanilla SRG lambda names such as
func_222123_a_ disappear and required injectors crash the game at startup
("Critical injection failure ... No refMap loaded"). This check loads every
mixin in the jar's arctic.mixins.json and verifies, against the same classes
Forge 36.2.34 runs (binpatched client plus vanilla SRG for unpatched classes):

- the mixin config names minVersion
- every target class exists, unless the mixin is @Pseudo
- every method/field selector, @Shadow, @Accessor and @Invoker exists, with
  the remapped SRG name and descriptor
- handler static/instance matches the target (Mixin 0.8.4)
- required INVOKE/FIELD injection points are present in the hooked method
"""
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
CACHE = MOD / "build" / "forge-cache-1165"
RUNTIME = CACHE / "runtime"
DIST_JAR = MOD / "dist" / "arctic-forge-1.16.5.jar"

INSTALLER_URL = (
    "https://maven.minecraftforge.net/net/minecraftforge/forge/"
    "1.16.5-36.2.34/forge-1.16.5-36.2.34-installer.jar"
)
FORGE_CLIENT = RUNTIME / "libraries/net/minecraftforge/forge/1.16.5-36.2.34/forge-1.16.5-36.2.34-client.jar"
SRG = RUNTIME / "libraries/net/minecraft/client/1.16.5-20210115.111550/client-1.16.5-20210115.111550-srg.jar"
FORGE_UNIVERSAL = RUNTIME / "libraries/net/minecraftforge/forge/1.16.5-36.2.34/forge-1.16.5-36.2.34-universal.jar"

INJECTOR_MARKERS = (
    "org.spongepowered.asm.mixin.injection.Inject(",
    "org.spongepowered.asm.mixin.injection.Redirect(",
    "org.spongepowered.asm.mixin.injection.ModifyArg(",
    "org.spongepowered.asm.mixin.injection.ModifyArgs(",
    "org.spongepowered.asm.mixin.injection.ModifyConstant(",
    "org.spongepowered.asm.mixin.injection.ModifyVariable(",
    "com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(",
    "com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(",
    "com.llamalad7.mixinextras.injector.ModifyExpressionValue(",
    "com.llamalad7.mixinextras.injector.ModifyReceiver(",
    "com.llamalad7.mixinextras.injector.ModifyReturnValue(",
    "com.llamalad7.mixinextras.injector.v2.WrapWithCondition(",
)

problems = []


def bad(message):
    print(message)
    problems.append(message)


def javap(*args):
    java_home = os.environ.get("JAVA_HOME")
    exe = str(Path(java_home) / "bin" / "javap") if java_home else "javap"
    return subprocess.run([exe, *args], capture_output=True, text=True).stdout


def download(url, dest: Path):
    if dest.exists():
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    print(f"downloading {dest.name}", flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "arctic-launcher-build"})
    with urllib.request.urlopen(req, timeout=120) as r:
        data = r.read()
    tmp = dest.with_name(dest.name + ".part")
    tmp.write_bytes(data)
    tmp.replace(dest)
    return dest


def ensure_runtime():
    """Install Forge 36.2.34 once so the checker sees the same patched classes players run."""
    if FORGE_CLIENT.exists() and SRG.exists() and FORGE_UNIVERSAL.exists():
        return
    RUNTIME.mkdir(parents=True, exist_ok=True)
    installer = download(INSTALLER_URL, CACHE / "forge-1.16.5-36.2.34-installer.jar")
    profiles = RUNTIME / "launcher_profiles.json"
    if not profiles.exists():
        profiles.write_text('{"profiles":{}}\n', encoding="utf-8")
    print("installing Forge 1.16.5-36.2.34 client for mixin checks", flush=True)
    r = subprocess.run(
        ["java", "-jar", str(installer), "--installClient", str(RUNTIME)],
        capture_output=True, text=True,
    )
    if r.returncode != 0 or not FORGE_CLIENT.exists() or not SRG.exists():
        sys.exit(f"Forge 1.16.5 client install failed:\n{r.stdout[-2000:]}{r.stderr[-2000:]}")


def class_body(text):
    m = re.search(r"^(?:public |protected |private )?(?:final |abstract )?(?:class|interface|enum) ", text, re.M)
    return text[m.start():] if m else text


def parse_members(javap_ps):
    body = class_body(javap_ps)
    methods, fields = [], []
    lines = body.splitlines()
    simple = None
    hm = re.search(r"(?:class|interface|enum) ([\w.$]+)", body)
    if hm:
        simple = hm.group(1).split(".")[-1]
    i = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("  ") and not line.startswith("    ") and line.rstrip().endswith(";"):
            decl = line.strip()[:-1]
            desc = None
            if i + 1 < len(lines) and "descriptor:" in lines[i + 1]:
                desc = lines[i + 1].split("descriptor:", 1)[1].strip()
            if "(" in decl:
                mm = re.search(r"([\w$<>]+)\(", decl)
                name = mm.group(1) if mm else None
                if name == simple:
                    name = "<init>"
                methods.append({"name": name, "desc": desc, "static": " static " in f" {decl} "})
            elif desc:
                fm = re.search(r"([\w$]+)$", decl)
                if fm:
                    fields.append({"name": fm.group(1), "desc": desc, "static": " static " in f" {decl} "})
        if line.strip() == "static {};":
            methods.append({"name": "<clinit>", "desc": "()V", "static": True})
        i += 1
    return methods, fields


class Runtime:
    def __init__(self):
        self.zips = [zipfile.ZipFile(p) for p in (FORGE_CLIENT, FORGE_UNIVERSAL, SRG)]
        self.tmp = tempfile.TemporaryDirectory()
        self.paths = {}
        self.member_cache = {}
        self.code_cache = {}

    def path_for(self, dotted):
        if dotted in self.paths:
            return self.paths[dotted]
        rel = dotted.replace(".", "/") + ".class"
        data = None
        for z in self.zips:
            try:
                data = z.read(rel)
                break
            except KeyError:
                continue
        if data is None:
            self.paths[dotted] = None
            return None
        dest = Path(self.tmp.name) / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        self.paths[dotted] = dest
        return dest

    def members_text(self, dotted):
        if dotted not in self.member_cache:
            p = self.path_for(dotted)
            self.member_cache[dotted] = javap("-p", "-s", str(p)) if p else ""
        return self.member_cache[dotted]

    def code_text(self, dotted):
        if dotted not in self.code_cache:
            p = self.path_for(dotted)
            self.code_cache[dotted] = javap("-p", "-c", "-s", str(p)) if p else ""
        return self.code_cache[dotted]

    def exists(self, dotted):
        return self.path_for(dotted) is not None

    def methods_fields(self, dotted):
        return parse_members(self.members_text(dotted))

    def hierarchy(self, dotted):
        chain = [dotted]
        seen = {dotted}
        for _ in range(10):
            text = self.members_text(chain[-1])
            head = class_body(text).split("{", 1)[0]
            parents = []
            m = re.search(r" extends ([\w.$]+)", head)
            if m and m.group(1) != "java.lang.Object":
                parents.append(m.group(1))
            im = re.search(r" implements ([\w.$, ]+)", head)
            if im:
                parents += [p.strip() for p in im.group(1).split(",")]
            added = False
            for p in parents:
                if p not in seen and self.exists(p):
                    chain.append(p)
                    seen.add(p)
                    added = True
            if not added:
                break
        return chain


def parse_mixin(path):
    text = javap("-v", "-p", str(path))
    body = class_body(text)
    targets = []
    mm = re.search(r"org\.spongepowered\.asm\.mixin\.Mixin\((.*?)(?:\n    \)|\n\))", body, re.S)
    if mm:
        block = mm.group(1)
        targets += [t.replace("/", ".") for t in re.findall(r"L([\w/$]+);", block)]
        targets += [t.replace("/", ".") for t in re.findall(r'"([\w/.$]+)"', block)]
    pseudo = "org.spongepowered.asm.mixin.Pseudo" in body
    handlers, shadows, accessors = [], [], []
    lines = body.splitlines()
    i = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("  ") and not line.startswith("   ") and line.rstrip().endswith(";") and "(" in line:
            decl = line.strip()
            static = " static " in f" {decl} "
            nm = re.search(r"([\w$]+)\(", decl)
            name = nm.group(1) if nm else None
            desc = None
            anns = []
            j = i + 1
            while j < len(lines) and (lines[j].startswith("    ") or lines[j].strip() == ""):
                if "descriptor:" in lines[j] and desc is None:
                    desc = lines[j].split("descriptor:", 1)[1].strip()
                anns.append(lines[j])
                j += 1
            ann = "\n".join(anns)
            if "org.spongepowered.asm.mixin.Shadow" in ann:
                shadows.append({"name": name, "desc": desc, "static": static})
            if "org.spongepowered.asm.mixin.gen.Accessor" in ann or "org.spongepowered.asm.mixin.gen.Invoker" in ann:
                vm = re.search(r'value="([^"]+)"', ann)
                accessors.append({
                    "name": name,
                    "target": vm.group(1) if vm else None,
                    "desc": desc,
                    "kind": "Invoker" if "Invoker" in ann else "Accessor",
                })
            if any(marker in ann for marker in INJECTOR_MARKERS) or "org.spongepowered.asm.mixin.Overwrite" in ann:
                sels = []
                sm = re.search(r"method=\[(.*?)\]", ann, re.S)
                if sm:
                    sels = re.findall(r'"([^"]+)"', sm.group(1))
                req = None
                rm = re.search(r"require=(\d+)", ann)
                if rm:
                    req = int(rm.group(1))
                at_targets = re.findall(r'target="([^"]+)"', ann)
                at_values = re.findall(r'value="([^"]+)"', ann)
                kind = "Overwrite" if "Overwrite" in ann else next(
                    (m.split(".")[-1].rstrip("(") for m in INJECTOR_MARKERS if m in ann), "Inject"
                )
                handlers.append({
                    "name": name, "desc": desc, "static": static, "selectors": sels,
                    "require": req, "at_targets": at_targets, "at_values": at_values, "kind": kind,
                })
            i = j
            continue
        i += 1
    return {"targets": targets, "handlers": handlers, "shadows": shadows, "accessors": accessors, "pseudo": pseudo}


def find_method(runtime, cls, selector):
    name, paren, rest = selector.partition("(")
    desc = "(" + rest if paren else None
    hits = []
    for c in runtime.hierarchy(cls):
        methods, _ = runtime.methods_fields(c)
        for m in methods:
            if name.startswith("/") and name.endswith("/"):
                if not re.search(name[1:-1], m["name"] or ""):
                    continue
            elif m["name"] != name:
                continue
            if desc and m["desc"] != desc:
                continue
            hits.append((c, m))
        if hits:
            return hits
    return hits


def method_code(runtime, cls, name, desc):
    text = runtime.code_text(cls)
    body = class_body(text)
    chunks = re.split(r"\n  (?=\S)", body)
    simple = cls.split(".")[-1]
    for chunk in chunks:
        head = chunk.split("\n", 1)[0]
        if desc and f"descriptor: {desc}" not in chunk:
            continue
        if name == "<init>":
            if re.search(rf"[ .]{re.escape(simple)}\(", head):
                return chunk
        elif name == "<clinit>":
            if "static {}" in head:
                return chunk
        elif re.search(rf"[ .]{re.escape(name)}\(", head):
            return chunk
    return ""


def has_invoke(runtime, cls, meth, target):
    code = method_code(runtime, cls, meth["name"], meth["desc"])
    if not code:
        return False
    if target.startswith("L") and "(" in target:
        owner, rest = target[1:].split(";", 1)
        name, desc = rest.split("(", 1)
        desc = "(" + desc
        owner_dot = owner.replace("/", ".")
        return f"{owner_dot}.{name}:{desc}" in code or f"{name}:{desc}" in code
    if target.startswith("L") and ":" in target:
        owner, rest = target[1:].split(";", 1)
        name, desc = rest.split(":", 1)
        owner_dot = owner.replace("/", ".")
        return f"{owner_dot}.{name}:{desc}" in code or f"{name}:{desc}" in code
    return True


def library_target(name):
    return not name.startswith(("net.minecraft.", "com.mojang."))


def main():
    jar = Path(sys.argv[1]) if len(sys.argv) > 1 else DIST_JAR
    if not jar.exists():
        sys.exit(f"build the Forge 1.16.5 jar first (python3 mod/forge/build_forge_1165.py): {jar} missing")
    ensure_runtime()
    runtime = Runtime()
    handlers_checked = 0
    shadows_checked = 0
    with zipfile.ZipFile(jar) as z, tempfile.TemporaryDirectory() as tmp:
        cfg = json.loads(z.read("arctic.mixins.json"))
        if cfg.get("minVersion") != "0.8":
            bad('arctic.mixins.json is missing "minVersion": "0.8"')
        mixins = list(cfg.get("client", [])) + list(cfg.get("mixins", []))
        pkg = cfg["package"].replace(".", "/")
        default_require = (cfg.get("injectors") or {}).get("defaultRequire", 0)
        for mixin in mixins:
            rel = f"{pkg}/{mixin}.class"
            if rel not in z.namelist():
                bad(f"{mixin}: class missing from jar")
                continue
            z.extract(rel, tmp)
            info = parse_mixin(Path(tmp) / rel)
            if not info["targets"]:
                bad(f"{mixin}: no @Mixin target")
                continue
            for target in info["targets"]:
                if not runtime.exists(target):
                    if info["pseudo"] or library_target(target):
                        continue
                    bad(f"{mixin}: target class missing {target}")
                    continue
                for sh in info["shadows"]:
                    shadows_checked += 1
                    sname = sh["name"][7:] if sh["name"] and sh["name"].startswith("shadow$") else sh["name"]
                    found = None
                    for c in runtime.hierarchy(target):
                        methods, fields = runtime.methods_fields(c)
                        for m in methods:
                            if m["name"] == sname and (not sh["desc"] or m["desc"] == sh["desc"]):
                                found = m
                                break
                        if found:
                            break
                        for f in fields:
                            if f["name"] == sname and (not sh["desc"] or f["desc"] == sh["desc"]):
                                found = f
                                break
                        if found:
                            break
                    if not found:
                        bad(f"{mixin}: @Shadow {sh['name']} {sh['desc']} missing in {target}")
                    elif found["static"] != sh["static"]:
                        bad(f"{mixin}: @Shadow {sh['name']} static mismatch in {target}")
                for acc in info["accessors"]:
                    tname = acc["target"]
                    if not tname:
                        n = acc["name"] or ""
                        for prefix in ("get", "set", "is", "call", "invoke"):
                            if n.startswith(prefix) and len(n) > len(prefix):
                                tname = n[len(prefix):]
                                tname = tname[0].lower() + tname[1:]
                                break
                    members = []
                    for c in runtime.hierarchy(target):
                        methods, fields = runtime.methods_fields(c)
                        members += methods + fields
                    if not any(x["name"] == tname for x in members):
                        bad(f"{mixin}: @{acc['kind']} {acc['name']} -> {tname} missing in {target}")
                for h in info["handlers"]:
                    handlers_checked += 1
                    sels = h["selectors"] or ([h["name"]] if h["kind"] == "Overwrite" else [])
                    matched, missing = [], []
                    for sel in sels:
                        hits = find_method(runtime, target, sel)
                        if hits:
                            matched.extend(hits)
                        else:
                            missing.append(sel)
                    req = default_require if h["require"] is None else h["require"]
                    if not matched:
                        if req:
                            bad(f"{mixin}.{h['name']}: {h['kind']} found no target {sels} in {target}")
                        continue
                    for c, meth in matched:
                        if h["kind"] != "Overwrite" and h["static"] != meth["static"]:
                            if meth["name"] == "<init>":
                                if "HEAD" in h["at_values"] and not h["static"]:
                                    bad(f"{mixin}.{h['name']}: instance handler at <init> HEAD")
                            else:
                                bad(
                                    f"{mixin}.{h['name']}: handler static={h['static']} but "
                                    f"{meth['name']}{meth['desc']} static={meth['static']}"
                                )
                        for at in h["at_targets"]:
                            if not at.startswith("L"):
                                continue
                            owner = at[1:].split(";", 1)[0]
                            if owner.startswith(("java/", "javax/")):
                                continue
                            if not has_invoke(runtime, c, meth, at) and req:
                                bad(f"{mixin}.{h['name']}: {c}.{meth['name']}{meth['desc']} missing {at}")
    print(
        f"forge 1.16.5 check: {handlers_checked} injector(s), {shadows_checked} @Shadow member(s) "
        f"checked in {jar.name}"
    )
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
