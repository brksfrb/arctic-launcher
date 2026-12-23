"""Check a built Forge jar's mixin hooks without starting the game.

Usage (JDK on JAVA_HOME):  python mod/forge/check_forge.py [1.8.9|1.7.10] [jar]    (default 1.8.9, mod/dist's jar)
Run after build_forge.py (mod/check.py forge-1.8.9 or forge-1.7.10 does both). Exit code 1 on any problem.

Forge's patched game classes are not available to a static check (they only exist inside a running Forge),
so this checks what can be: every mixin INVOKE target that is Forge's own (net/minecraftforge/..., cpw/mods/fml/...)
must exist, with that exact descriptor, in the pinned Forge jar; and on 1.8.9 the 1.7 item position mixin must not hook
the call that applies an item model's transform, in any of its forms: vanilla's calls are gone from Forge's
RenderItem, and Forge's own (ForgeHooksClient.handleCameraTransforms) is gone from OptiFine's copy of that
class, which calls it by reflection. Either one crashed the game at startup ("Critical injection failure ...
0/1"). The mixin's hooks must also all be optional (require = 0), so a place it cannot find costs the
feature and not the start of the game. And it must hook the two places it does use (the step before the
transform and the draw of the model), under RenderItem's real SRG names.
It also checks that every @Shadow field was renamed to its SRG name: Mixin looks shadows up by name at
runtime (no refmap), so a field left with its Yarn name fails only when Forge applies the mixin in game.
On 1.7.10 it also checks what keeps the jar working in a modpack: no loose Mixin, MixinExtras or ASM class, every
class for Java 8 or older, the MixinExtras builds each for one ASM, the strict and the normal mixin config the same
but for "required", and a low priority on every mixin with a @Redirect (build.gradle, yieldToOtherMods).
To check the hooks for real, start the game with -Darctic.mixin.strict=true -Dmixin.debug.countInjections=true and
have a mod call MixinEnvironment.audit().
"""
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
MC = next((a for a in sys.argv[1:] if a in ("1.8.9", "1.7.10")), "1.8.9")
SUFFIX = "" if MC == "1.8.9" else f"-{MC}"
FORGE_JAR = MOD / "build" / "forge-cache" / f"forge-universal{SUFFIX}.jar"
SRG_ZIP = MOD / "build" / "forge-cache" / f"mcp-srg{SUFFIX}.zip"
problems = []


def bad(message):
    print(message)
    problems.append(message)


def javap(*args):
    java_home = os.environ.get("JAVA_HOME")
    exe = str(Path(java_home) / "bin" / "javap") if java_home else "javap"
    return subprocess.run([exe, *args], capture_output=True, text=True).stdout


def srg_classes():
    """Obfuscated -> SRG class names (joined.srg): Forge's jar refers to game classes by their obfuscated names
    and Forge renames them when it loads them."""
    with zipfile.ZipFile(SRG_ZIP) as z:
        lines = z.read("joined.srg").decode().splitlines()
    return dict(line.split()[1:3] for line in lines if line.startswith("CL: "))


def srg_methods(owner):
    """(SRG name, SRG descriptor) of every method of an SRG class (joined.srg)."""
    with zipfile.ZipFile(SRG_ZIP) as z:
        lines = z.read("joined.srg").decode().splitlines()
    found = set()
    for line in lines:
        if line.startswith("MD: "):
            name, desc = line.split()[3:5]
            if name.rsplit("/", 1)[0] == owner:
                found.add((name.rsplit("/", 1)[1], desc))
    return found


def srg_fields():
    """SRG class -> its SRG field names, and every SRG field name (joined.srg has no field types)."""
    with zipfile.ZipFile(SRG_ZIP) as z:
        lines = z.read("joined.srg").decode().splitlines()
    by_class = {}
    for line in lines:
        if line.startswith("FD: "):
            owner, name = line.split()[2].rsplit("/", 1)
            by_class.setdefault(owner, set()).add(name)
    return by_class, set().union(*by_class.values())


def shadow_fields(text):
    """(name, descriptor) of each @Shadow field in a javap -v -p listing."""
    found = []
    for block in text.split("\n\n"):
        m = re.search(r"^  [\w$.<>\[\], ]*?([\w$]+);\n    descriptor: (\S+)\n", block, re.M)
        if m and "org.spongepowered.asm.mixin.Shadow" in block and "(" not in m.group(2):
            found.append((m.group(1), m.group(2)))
    return found


# Looks only: without them the game plays the same, so no hook of theirs may be able to stop it starting.
OPTIONAL = ["OldItemPositionMixin", "OldAnimationsMixin", "OldHeldLayerMixin", "OldBlockingArmMixin", "OldUseSwingMixin",
            "OldFishingLineMixin", "OldSneakMixin", "HeldItemTweakMixin", "HeldItemRendererMixin", "LivingEntityRendererMixin"]
HOOK = r"org\.spongepowered\.asm\.mixin\.injection\.(?:Inject|Redirect|ModifyArg|ModifyArgs|ModifyConstant|ModifyVariable)\("


def required_hooks(text):
    """How many injector annotations in a javap -v listing lack require=0."""
    blocks = re.split(HOOK, text)[1:]
    return sum(1 for b in blocks if not re.search(r"^\s+require=0\s*$", b.split("\n    MethodParameters")[0].split("\n\n")[0], re.M))


def mixin_targets(text):
    m = re.search(r"org\.spongepowered\.asm\.mixin\.Mixin\(\s*value=\[([^\]]*)\]", text)
    return re.findall(r"L([\w/$]+);", m.group(1)) if m else []


def to_srg(desc, classes):
    return re.sub(r"L([\w/$]+);", lambda m: "L" + classes.get(m.group(1), m.group(1)) + ";", desc)


def obf_methods(srg_name):
    """The obfuscated (name, descriptor)s of an SRG method name."""
    with zipfile.ZipFile(SRG_ZIP) as z:
        lines = z.read("joined.srg").decode().splitlines()
    parts = [line.split() for line in lines if line.startswith("MD: ")]
    return {(p[1].rsplit("/", 1)[1], p[2]) for p in parts if p[3].endswith("/" + srg_name)}


def check_pack_safe(z):
    """1.7.10: what lets the jar sit next to any modpack's own Mixin."""
    names = z.namelist()
    for name in names:
        if name.startswith(("org/spongepowered/", "org/objectweb/", "com/llamalad7/", "com/google/", "META-INF/services/")):
            bad(f"{name} is loose in the jar: it would mix with the same class of another mod's Mixin")
    asm = {"lib": b"Lorg/spongepowered/asm/lib/", "libraries": b"Lorg/spongepowered/libraries/org/objectweb/asm/",
           "asm": b"Lorg/objectweb/asm/"}
    jars = {n: zipfile.ZipFile(io.BytesIO(z.read(n))) for n in names if n.startswith("META-INF/arctic/")}
    for need in ("mixin", *(f"mixinextras-{a}" for a in asm)):
        if f"META-INF/arctic/{need}.jar" not in jars:
            bad(f"the jar lacks META-INF/arctic/{need}.jar")
    for where, source in [(z.filename, z), *jars.items()]:
        for name in source.namelist():
            if name.endswith(".class") and (major := int.from_bytes(source.read(name)[6:8], "big")) > 52:
                bad(f"{where}: {name} is for Java {major - 44}, Forge 1.7.10 runs on 8")
    for kind in asm:
        source = jars.get(f"META-INF/arctic/mixinextras-{kind}.jar")
        for name in source.namelist() if source else ():
            data = source.read(name)
            for other, package in asm.items():
                if other != kind and name.endswith(".class") and package in data:
                    bad(f"mixinextras-{kind}.jar: {name} uses the ASM of {other}")
    config, strict = (json.loads(z.read(f"arctic-legacy.{s}mixins.json")) for s in ("", "strict."))
    if strict["injectors"].pop("defaultRequire") != 1 or config["injectors"].pop("defaultRequire") != 0 or config != strict:
        bad("the strict and the normal mixin config differ in more than defaultRequire (1 and 0)")
    for mixin in config["client"]:
        if f"com/arcticlauncher/legacy/mixin/{mixin}.class" not in names:
            bad(f"{mixin} is in the mixin config but not in the jar")


def check_yields(name, text):
    """1.7.10: a mixin with a @Redirect or @ModifyConstant has a priority below the default, so another mod's wins."""
    if re.search(r"mixin\.injection\.(?:Redirect|ModifyConstant)\(", text) and not re.search(r"^\s+priority=\d{1,3}\s*$", text, re.M):
        bad(f"{name} has a @Redirect or @ModifyConstant but no priority below 1000: it would take the place of another mod's")


def main():
    jars = [a for a in sys.argv[1:] if a != MC]
    jar = Path(jars[0]) if jars else MOD / "dist" / f"arctic-forge-{MC}.jar"
    if not jar.exists() or not FORGE_JAR.exists():
        sys.exit(f"build the Forge jar first (python3 mod/build.py {MC} forge-{MC}): {jar} / {FORGE_JAR} missing")
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(jar) as z:
        mixins = [n for n in z.namelist() if n.startswith("com/arcticlauncher/legacy/mixin/") and n.endswith(".class")]
        z.extractall(tmp, mixins)
        if MC == "1.7.10":
            check_pack_safe(z)
        forge_targets = set()
        by_class = {}
        listings = {}
        fields_of, all_fields = srg_fields()
        shadows = 0
        for name in mixins:
            text = javap("-v", "-p", str(Path(tmp) / name))
            targets = re.findall(r'target="(L[\w/$]+;[\w<>$]+\([^"]*)"', text)
            by_class[name.rsplit("/", 1)[1][:-6]] = targets
            listings[name.rsplit("/", 1)[1][:-6]] = text
            forge_targets.update(t for t in targets if t.startswith(("Lnet/minecraftforge/", "Lcpw/mods/fml/")))
            if MC == "1.7.10":
                check_yields(name.rsplit("/", 1)[1][:-6], text)
            owners = mixin_targets(text)
            for field, desc in shadow_fields(text):
                shadows += 1
                name = field[len("shadow$"):] if field.startswith("shadow$") else field
                if any(name in fields_of.get(owner, ()) for owner in owners):
                    continue
                if name not in all_fields:
                    # Not an SRG field name at all: tiny-remapper left the Yarn name, Forge can't find it.
                    bad(f"{name}: @Shadow field {field} {desc} was not remapped to SRG (targets {owners})")
                # Else an SRG field of another class: inherited by the target (Entity's x in a
                # PlayerEntity mixin); joined.srg has no class hierarchy to check that further.
    classes = srg_classes()
    for target in sorted(forge_targets):
        owner, rest = target[1:].split(";", 1)
        method, desc = rest.split("(", 1)
        if method.startswith("func_"):
            # A game method Forge's class inherits: Forge's jar calls it by its obfuscated name, on its own class.
            code = javap("-c", "-cp", str(FORGE_JAR), "-p", owner.replace("/", "."))
            if not any(re.search(rf"Method {re.escape(name)}:{re.escape(d)}", code) for name, d in obf_methods(method)):
                bad(f"Forge class {owner} never calls {method}({desc}")
            continue
        listing = javap("-cp", str(FORGE_JAR), "-p", "-s", owner.replace("/", "."))
        descs = [to_srg("(" + d, classes) for d in re.findall(r"\b" + re.escape(method) + r"\(.*\);\s*\n\s*descriptor: \((.*)$", listing, re.M)]
        if "(" + desc not in descs:
            bad(f"Forge target {owner}.{method}({desc} is not in the Forge jar")
    item = by_class.get("OldItemPositionMixin")
    if MC == "1.7.10":
        # 1.7.10 has the old animations of its own.
        if item is not None:
            bad("OldItemPositionMixin is in the 1.7.10 jar")
    elif item is None:
        bad("OldItemPositionMixin is missing from the Forge jar")
    elif any("ForgeHooksClient" in t or "isNegativeScale" in t or "ModelTransformation;apply" in t
             or "func_183005_a" in t or "func_181689_a" in t for t in item):
        bad("OldItemPositionMixin hooks the model transform call itself, which Forge or OptiFine replaces")
    else:
        # What it must hook instead: the call before the transform and the call that draws the model, both
        # RenderItem's own methods under their real SRG names. Without both it places nothing.
        methods = srg_methods("net/minecraft/client/renderer/entity/RenderItem")
        stack, model = "Lnet/minecraft/item/ItemStack;", "Lnet/minecraft/client/resources/model/IBakedModel;"
        for what, desc in (("the step before the model transform", f"({stack})V"), ("the model draw", f"({stack}{model})V")):
            hits = [t for t in item if t.startswith("Lnet/minecraft/client/renderer/entity/RenderItem;") and t.endswith(desc)]
            if not hits:
                bad(f"OldItemPositionMixin has no hook on {what} (RenderItem method {desc})")
            for t in hits:
                method = t.split(";", 1)[1].split("(", 1)[0]
                if (method, desc) not in methods:
                    bad(f"OldItemPositionMixin hooks RenderItem.{method}{desc}, which is not a method of RenderItem")
    for name, text in listings.items() if MC == "1.7.10" else ():
        # The config makes every hook optional there; one that says otherwise itself could stop a modpack.
        if re.search(r"^\s+(?:require|expect)=[1-9]", text, re.M):
            bad(f"{name}: a hook is required whatever the config says (a miss would crash the game)")
    for name in OPTIONAL if MC == "1.8.9" else ():
        if name in listings and required_hooks(listings[name]):
            bad(f"{name}: {required_hooks(listings[name])} hook(s) without require = 0 (a miss would crash the game)")
    print(f"forge check: {len(forge_targets)} Forge-owned mixin target(s), {shadows} @Shadow field(s) checked in {jar.name}")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
