"""Check the built Forge 1.8.9 jar's mixin hooks without starting the game.

Usage (JDK on JAVA_HOME):  python mod/forge/check_forge.py [jar]      (default mod/dist/arctic-forge-1.8.9.jar)
Run after build_forge.py (mod/check.py forge-1.8.9 does both). Exit code 1 on any problem.

Forge's patched game classes are not available to a static check (they only exist inside a running Forge),
so this checks what can be: every mixin INVOKE target that is Forge's own (net/minecraftforge/...) must
exist, with that exact descriptor, in the pinned Forge jar; and the 1.7 item position mixin must not hook
the call that applies an item model's transform, in any of its forms: vanilla's calls are gone from Forge's
RenderItem, and Forge's own (ForgeHooksClient.handleCameraTransforms) is gone from OptiFine's copy of that
class, which calls it by reflection. Either one crashed the game at startup ("Critical injection failure ...
0/1"). The mixin's hooks must also all be optional (require = 0), so a place it cannot find costs the
feature and not the start of the game. And it must hook the two places it does use (the step before the
transform and the draw of the model), under RenderItem's real SRG names.
It also checks that every @Shadow field was renamed to its SRG name: Mixin looks shadows up by name at
runtime (no refmap), so a field left with its Yarn name fails only when Forge applies the mixin in game.
"""
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
FORGE_JAR = MOD / "build" / "forge-cache" / "forge-universal.jar"
SRG_ZIP = MOD / "build" / "forge-cache" / "mcp-srg.zip"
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


def main():
    jar = Path(sys.argv[1]) if len(sys.argv) > 1 else MOD / "dist" / "arctic-forge-1.8.9.jar"
    if not jar.exists() or not FORGE_JAR.exists():
        sys.exit(f"build the Forge jar first (python3 mod/build.py 1.8.9 forge-1.8.9): {jar} / {FORGE_JAR} missing")
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(jar) as z:
        mixins = [n for n in z.namelist() if n.startswith("com/arcticlauncher/legacy/mixin/") and n.endswith(".class")]
        z.extractall(tmp, mixins)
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
            forge_targets.update(t for t in targets if t.startswith("Lnet/minecraftforge/"))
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
        listing = javap("-cp", str(FORGE_JAR), "-p", "-s", owner.replace("/", "."))
        descs = [to_srg("(" + d, classes) for d in re.findall(r"\b" + re.escape(method) + r"\(.*\);\s*\n\s*descriptor: \((.*)$", listing, re.M)]
        if "(" + desc not in descs:
            bad(f"Forge target {owner}.{method}({desc} is not in the Forge jar")
    item = by_class.get("OldItemPositionMixin")
    if item is None:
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
    for name in OPTIONAL:
        if name in listings and required_hooks(listings[name]):
            bad(f"{name}: {required_hooks(listings[name])} hook(s) without require = 0 (a miss would crash the game)")
    print(f"forge check: {len(forge_targets)} Forge-owned mixin target(s), {shadows} @Shadow field(s) checked in {jar.name}")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
