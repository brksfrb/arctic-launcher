"""Build the Arctic Client for Forge 1.16.5.

Usage: python3 mod/forge/build_forge_1165.py [--offline]
Writes mod/dist/arctic-forge-1.16.5.jar.
"""
import hashlib
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
CACHE = MOD / "build" / "forge-cache-1165"
CACHE_SHARED = MOD / "build" / "forge-cache"
DIST = MOD / "dist"
MC = "1.16.5"
GRADLE_CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"

MCP_CONFIG_URL = (
    "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp_config/"
    "1.16.5-20210115.111550/mcp_config-1.16.5-20210115.111550.zip"
)
TINY_REMAPPER_URL = "https://maven.fabricmc.net/net/fabricmc/tiny-remapper/0.10.4/tiny-remapper-0.10.4-fat.jar"
MIXINEXTRAS_URL = "https://repo.maven.apache.org/maven2/io/github/llamalad7/mixinextras-common/0.3.5/mixinextras-common-0.3.5.jar"

MANIFEST = (
    "Manifest-Version: 1.0\r\n"
    "Specification-Title: arctic\r\n"
    "Specification-Vendor: Arctic Launcher\r\n"
    "Specification-Version: 1\r\n"
    "Implementation-Title: arctic\r\n"
    "Implementation-Version: 1.0.0\r\n"
    "MixinConfigs: arctic.mixins.json\r\n"
    "\r\n"
)

MODS_TOML = """modLoader="javafml"
loaderVersion="[36,)"
license="GPL-3.0-only"

[[mods]]
modId="arctic"
version="1.0.0"
displayName="Arctic Client"
description='''Arctic Launcher's client: menus, HUD widgets, friends and more.'''

[[dependencies.arctic]]
    modId="forge"
    mandatory=true
    versionRange="[36,)"
    ordering="NONE"
    side="CLIENT"

[[dependencies.arctic]]
    modId="minecraft"
    mandatory=true
    versionRange="[1.16.5]"
    ordering="NONE"
    side="CLIENT"
"""


def download(url, dest: Path):
    if dest.exists():
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    print(f"downloading {dest.name}", flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "arctic-launcher-build"})
    with urllib.request.urlopen(req, timeout=60) as r:
        data = r.read()
    tmp = dest.with_name(dest.name + ".part")
    tmp.write_bytes(data)
    tmp.replace(dest)
    return dest


def run(cmd, **kwargs):
    r = subprocess.run(cmd, capture_output=True, text=True, **kwargs)
    if r.returncode != 0:
        sys.exit(f"{' '.join(map(str, cmd[:4]))} failed:\n{r.stdout[-3000:]}{r.stderr[-3000:]}")
    return r


def first(pattern):
    found = sorted(p for p in GRADLE_CACHE.glob(pattern) if not p.name.endswith(".backup"))
    if not found:
        sys.exit(f"not in Gradle cache: {pattern}")
    return found[-1]


def remap_desc(desc, cls_map):
    return re.sub(r"L([^;]+);", lambda m: "L" + cls_map.get(m.group(1), m.group(1)) + ";", desc)


def compose_named_to_srg(tiny_path: Path, mcp_zip: Path, out_tiny: Path):
    # Parse Loom mappings.tiny (v2: official -> intermediary -> named)
    off_to_named_cls = {}
    off_fields = {}   # (off_cls, off_name, off_desc) -> named_name
    off_methods = {}  # (off_cls, off_name, off_desc) -> named_name
    cur = None
    lines = tiny_path.read_text(encoding="utf-8").splitlines()
    header = lines[0].split("\t")
    # Header is: tiny 2 0 official intermediary named (or official named)
    ns = header[3:]
    off_idx = ns.index("official") if "official" in ns else 0
    named_idx = ns.index("named") if "named" in ns else len(ns) - 1
    for line in lines[1:]:
        parts = line.split("\t")
        if parts[0] == "c":
            off_c = parts[1 + off_idx]
            nam_c = parts[1 + named_idx] if len(parts) > 1 + named_idx and parts[1 + named_idx] else off_c
            cur = off_c
            off_to_named_cls[off_c] = nam_c
        elif parts[0] == "" and cur and len(parts) >= 3 + named_idx and parts[1] in ("f", "m"):
            desc = parts[2]
            off_n = parts[3 + off_idx]
            nam_n = parts[3 + named_idx] if len(parts) > 3 + named_idx and parts[3 + named_idx] else off_n
            if parts[1] == "f":
                off_fields[(cur, off_n, desc)] = nam_n
            else:
                off_methods[(cur, off_n, desc)] = nam_n

    # Parse TSRG v1 config/joined.tsrg (official -> srg)
    srg_cls = {}
    srg_fields = {}   # (off_cls, off_name) -> srg_name
    srg_methods = {}  # (off_cls, off_name, off_desc) -> srg_name
    with zipfile.ZipFile(mcp_zip) as z:
        tsrg = z.read("config/joined.tsrg").decode("utf-8")
    cur_off = None
    for line in tsrg.splitlines():
        if not line or line.startswith("#"):
            continue
        if not line.startswith("\t"):
            a, b = line.split()
            cur_off = a
            srg_cls[a] = b
        else:
            parts = line.strip().split()
            if len(parts) == 2:
                srg_fields[(cur_off, parts[0])] = parts[1]
            elif len(parts) == 3:
                srg_methods[(cur_off, parts[0], parts[1])] = parts[2]

    out = ["v1\tnamed\tsrg"]
    for off_c, nam_c in sorted(off_to_named_cls.items()):
        srg_c = srg_cls.get(off_c, nam_c)
        out.append(f"CLASS\t{nam_c}\t{srg_c}")
    for (off_c, off_n, desc), nam_n in sorted(off_fields.items()):
        srg_n = srg_fields.get((off_c, off_n))
        if srg_n and srg_n != nam_n:
            out.append(f"FIELD\t{off_to_named_cls[off_c]}\t{remap_desc(desc, off_to_named_cls)}\t{nam_n}\t{srg_n}")
    for (off_c, off_n, desc), nam_n in sorted(off_methods.items()):
        srg_n = srg_methods.get((off_c, off_n, desc))
        if srg_n and srg_n != nam_n:
            out.append(f"METHOD\t{off_to_named_cls[off_c]}\t{remap_desc(desc, off_to_named_cls)}\t{nam_n}\t{srg_n}")
    out_tiny.parent.mkdir(parents=True, exist_ok=True)
    out_tiny.write_text("\n".join(out) + "\n", encoding="utf-8")


def replace_utf8(class_bytes, old, new):
    """Replace one UTF-8 constant-pool entry. Mixin selectors are plain UTF-8 strings."""
    if class_bytes[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("not a class file")
    old_b, new_b = old.encode("utf-8"), new.encode("utf-8")
    count = int.from_bytes(class_bytes[8:10], "big")
    i = 10
    idx = 1
    out = bytearray(class_bytes[:10])
    replaced = 0
    while idx < count:
        tag = class_bytes[i]
        start = i
        i += 1
        if tag == 1:
            length = int.from_bytes(class_bytes[i:i + 2], "big")
            data = class_bytes[i + 2:i + 2 + length]
            i += 2 + length
            if data == old_b:
                out.append(1)
                out += len(new_b).to_bytes(2, "big")
                out += new_b
                replaced += 1
            else:
                out += class_bytes[start:i]
        elif tag in (7, 8, 16, 19, 20):
            i += 2
            out += class_bytes[start:i]
        elif tag in (15,):
            i += 3
            out += class_bytes[start:i]
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            i += 4
            out += class_bytes[start:i]
        elif tag in (5, 6):
            i += 8
            out += class_bytes[start:i]
            idx += 1
        else:
            raise ValueError(f"unknown constant pool tag {tag}")
        idx += 1
    out += class_bytes[i:]
    if replaced == 0:
        raise ValueError(f"UTF-8 constant not found: {old}")
    return bytes(out)


# Remapped Fabric selectors -> the names Forge 36.2.34 actually has after recompiling patched classes.
FORGE_1165_SELECTORS = {
    "com/arcticlauncher/mod/mixin/EnchantTooltipNbtMixin.class": [
        (
            "func_222123_a_(Ljava/util/List;Lnet/minecraft/nbt/CompoundNBT;Lnet/minecraft/enchantment/Enchantment;)V",
            "lambda$appendEnchantmentNames$7",
        ),
    ],
    "com/arcticlauncher/mod/mixin/ScreenshotMixin.class": [
        (
            "func_228049_a_(Lnet/minecraft/client/renderer/texture/NativeImage;Ljava/io/File;Ljava/util/function/Consumer;)V",
            "lambda$_grab$2",
        ),
    ],
    "com/arcticlauncher/mod/mixin/SkyFogOldMixin.class": [
        (
            "func_228372_a_(Lnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/client/renderer/FogRenderer$FogType;FZ)V",
            "setupFog(Lnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/client/renderer/FogRenderer$FogType;FZF)V",
        ),
    ],
}


def retarget_forge_1165_mixins(name, data):
    """Point Forge 1.16.5 mixins at the methods Forge's binpatcher actually left in the class.

    Forge recompiles patched classes, so vanilla SRG lambda names disappear and some
    methods move to a new overload. Fabric keeps the original selectors.
    """
    if name == "arctic.mixins.json":
        text = data.decode("utf-8")
        if '"minVersion"' not in text:
            text = text.replace('"required": true,', '"required": true,\n\t"minVersion": "0.8",', 1)
        return text.encode("utf-8")
    for old, new in FORGE_1165_SELECTORS.get(name, ()):
        data = replace_utf8(data, old, new)
    return data


def compile_java(sources, out: Path, cp):
    out.mkdir(parents=True, exist_ok=True)
    sep = ";" if sys.platform == "win32" else ":"
    cmd = ["javac", "--release", "8", "-nowarn", "-d", str(out)]
    if cp:
        cmd += ["-cp", sep.join(map(str, cp))]
    cmd += [str(p) for p in sources]
    run(cmd)


def build():
    CACHE.mkdir(parents=True, exist_ok=True)
    mcp_zip = download(MCP_CONFIG_URL, CACHE / "mcp_config-1.16.5.zip")
    remapper_jar = CACHE_SHARED / "tiny-remapper.jar"
    if not remapper_jar.exists():
        remapper_jar = download(TINY_REMAPPER_URL, CACHE / "tiny-remapper.jar")
    extras_jar = CACHE_SHARED / "mixinextras-common-0.3.5.jar"
    if not extras_jar.exists():
        extras_jar = download(MIXINEXTRAS_URL, CACHE / "mixinextras-common-0.3.5.jar")

    # 1. Build Fabric 1.16.5 dev jar (Mojang named mappings!)
    gradlew = MOD / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    run([str(gradlew), "-p", "versions/fabric", "jar", "-q",
         f"-Pminecraft_version={MC}", f"-Pcovers={MC}", *sys.argv[1:]], cwd=MOD)
    dev_jars = sorted((MOD / "versions/fabric/build/devlibs").glob(f"*{MC}*-dev.jar"))
    if not dev_jars:
        dev_jars = sorted((MOD / "versions/fabric/build/libs").glob(f"*{MC}*-dev.jar"))
    if not dev_jars:
        sys.exit("could not find 1.16.5 dev jar")
    dev_jar = dev_jars[-1]
    print(f"using dev jar: {dev_jar.name}", flush=True)

    # 2. Compose named -> srg tiny mapping
    loom_tiny = first(f"fabric-loom/{MC}/loom.mappings.1_16_5.*/mappings.tiny")
    tiny_out = CACHE / "named-to-srg-1.16.5.tiny"
    compose_named_to_srg(loom_tiny, mcp_zip, tiny_out)

    # 3. Remap dev jar (named -> srg, including Mixin annotations!)
    tool_classes = CACHE / "remap-classes"
    compile_java([HERE / "tool" / "Remap.java"], tool_classes, [remapper_jar])
    named_mc = first(f"fabric-loom/minecraftMaven/net/minecraft/minecraft-merged/{MC}-loom.mappings.1_16_5.*/*.jar")
    sep = ";" if sys.platform == "win32" else ":"
    remapped = CACHE / "arctic-srg-1.16.5.jar"
    remapped.unlink(missing_ok=True)
    run(["java", "-cp", sep.join([str(remapper_jar), str(tool_classes)]), "Remap",
         str(dev_jar), str(remapped), str(tiny_out), "named", "srg", str(named_mc)])

    # 4. Compile Forge 1.16.5 FabricLoader shim + @Mod("arctic") entrypoint
    stub_classes = CACHE / "stub-classes"
    compile_java(sorted((HERE / "stub1165").rglob("*.java")), stub_classes, [])
    shim_classes = CACHE / "shim-classes"
    compile_java(sorted((HERE / "shim1165").rglob("*.java")), shim_classes, [stub_classes])

    # 5. Pack arctic-forge-1.16.5.jar
    DIST.mkdir(exist_ok=True)
    out = DIST / f"arctic-forge-{MC}.jar"
    seen = set()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("META-INF/MANIFEST.MF", MANIFEST)
        z.writestr("META-INF/mods.toml", MODS_TOML)
        seen.update({"META-INF/MANIFEST.MF", "META-INF/mods.toml"})

        def add(name, data):
            if name not in seen and not name.endswith("/"):
                seen.add(name)
                z.writestr(name, data)

        with zipfile.ZipFile(remapped) as src:
            for info in src.infolist():
                if info.filename == "fabric.mod.json" or info.filename.startswith("META-INF/"):
                    continue
                add(info.filename, retarget_forge_1165_mixins(info.filename, src.read(info)))
        for path in sorted(shim_classes.rglob("*.class")):
            add(path.relative_to(shim_classes).as_posix(), path.read_bytes())
        with zipfile.ZipFile(extras_jar) as src:
            for info in src.infolist():
                if info.filename.startswith(("com/llamalad7/", "LICENSE")):
                    add(info.filename, src.read(info))
    print(f"wrote {out} ({out.stat().st_size // 1024} KiB)", flush=True)


if __name__ == "__main__":
    build()
