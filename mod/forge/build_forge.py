"""Build the Arctic Client for Forge 1.8.9 and Forge 1.7.10.

Usage (JDK on JAVA_HOME):  python mod/forge/build_forge.py [1.8.9] [1.7.10] [--offline]
Writes mod/dist/arctic-forge-<version>.jar (no version named: both).

The client is written against Yarn names for Legacy Fabric. Forge runs mods against SRG names
(net/minecraft/client/Minecraft, func_71410_x...), so the Forge flavour of the legacy build (gradle
-Pforge=true: loader-specific mixins are replaced) is remapped Yarn -> SRG with
tiny-remapper, mixin annotations included, then packed with:
  - a few stand-in classes for the Fabric Loader calls the client makes (forge/shim),
  - 1.8.9: Essential's build of Sponge Mixin for legacy Forge (with relocated Guava), and MixinExtras,
  - a manifest that makes Forge load the jar as a mod and Mixin read arctic-legacy.mixins.json.

1.7.10 modpacks bring their own Mixin, and a second copy of its classes on the class path stops the game. So the
1.7.10 jar has none loose: Arctic's own tweaker (forge/boot17, ArcticTweaker) uses the Mixin that is there, or else
the one kept as a jar inside this jar (META-INF/arctic/mixin.jar: UniMixins' build, which most packs use too).
MixinExtras is moved into Arctic's package and kept the same way, once for each ASM package those Mixins use.
Everything downloaded is kept under mod/build/forge-cache.
"""
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
CACHE = MOD / "build" / "forge-cache"
DIST = MOD / "dist"
FORGE = {"1.8.9": "1.8.9-11.15.1.2318-1.8.9", "1.7.10": "1.7.10-10.13.4.1614-1.7.10"}
GRADLE_CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
YARN_BUILD = {"1.8.9": "1.8.9+build.604-v2", "1.7.10": "1.7.10+build.603-v2"}

# name: (url, SHA-256). Checked on download and on every use of the cached file, because the Mixin classes
# and services below end up inside the jar players run.
DOWNLOADS = {
    "forge-universal.jar": (
        f"https://maven.minecraftforge.net/net/minecraftforge/forge/{FORGE['1.8.9']}/forge-{FORGE['1.8.9']}-universal.jar",
        "596512ad5f12f95d8a3170321543d4455d23b8fe649c68580c5f828fe74f6668",
    ),
    "mcp-srg.zip": (
        "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp/1.8.9/mcp-1.8.9-srg.zip",
        "ea6fdd37e68569a378fd149b0ab7cfede1de7fa3e794f4ed81f9018366fbdc51",
    ),
    "forge-universal-1.7.10.jar": (
        f"https://maven.minecraftforge.net/net/minecraftforge/forge/{FORGE['1.7.10']}/forge-{FORGE['1.7.10']}-universal.jar",
        "00d1ca02192c7efb87da95552ebf247021f1e1d642f86d0a03076314def11529",
    ),
    "mcp-srg-1.7.10.zip": (
        "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp/1.7.10/mcp-1.7.10-srg.zip",
        "d49df5c445dcf00ada532ab3b0e4283bf4b05ac13f210647658dfd3cec8b34c2",
    ),
    "unimixins-mixin-0.3.2.jar": (
        "https://github.com/LegacyModdingMC/UniMixins/releases/download/0.3.2/"
        "%2Bunimixins-mixin-1.7.10-0.3.2%2Bunimix.0.15.6-mixin.0.8.7.jar",
        "0a04c3a23a52b7180ea84f194ca897ad45ced448c6d6910c50b3db693ac036a5",
    ),
    # Only compiled against (Forge 1.7.10's own libraries).
    "launchwrapper-1.12.jar": (
        "https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar",
        "57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f",
    ),
    "log4j-api-2.0-beta9.jar": (
        "https://repo.maven.apache.org/maven2/org/apache/logging/log4j/log4j-api/2.0-beta9/log4j-api-2.0-beta9.jar",
        "eb0ca9bdd938f80711152a758d6bc331a8b0d769199d457294dc67ed03f73498",
    ),
    "tiny-remapper.jar": (
        "https://maven.fabricmc.net/net/fabricmc/tiny-remapper/0.10.4/tiny-remapper-0.10.4-fat.jar",
        "aff82c3e052d031be8cba33f97a5e4d1b0098f6a9e942f4457706f751b4032b2",
    ),
    "mixin-0.2.0+mixin.0.8.7.jar": (
        "https://repo.essential.gg/repository/maven-public/gg/essential/mixin/0.2.0+mixin.0.8.7/"
        "mixin-0.2.0+mixin.0.8.7.jar",
        "f30dc144a343989e06b4f379be55efa0cd37d4e038b161665b73e7d0388a5df6",
    ),
    "mixinextras-common-0.3.5.jar": (
        "https://repo.maven.apache.org/maven2/io/github/llamalad7/mixinextras-common/0.3.5/mixinextras-common-0.3.5.jar",
        "03abee14a54beea63cd89414716f45af2d096f12919ffe4d1df28df847341ab2",
    ),
    "LICENSE_EssentialLoader": (
        "https://raw.githubusercontent.com/SparkUniverse/EssentialLoader/4157cb5cf2acce9147b3882c68a8c2af4caafc5a/LICENSE",
        "cb2ddbe45204d25ca565cc530b181bbadd396ef3223350045955f056a5a9747d",
    ),
    "LICENSE_Guava": (
        "https://raw.githubusercontent.com/google/guava/v21.0/COPYING",
        "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
    ),
}
MIXIN_SERVICES = {
    "META-INF/services/org.spongepowered.asm.service.IMixinService",
    "META-INF/services/org.spongepowered.asm.service.IMixinServiceBootstrap",
    "META-INF/services/org.spongepowered.asm.service.IGlobalPropertyService",
}

# The 1.7.10 jar's MixinExtras: its package, and the ASM package of the Mixins it can meet (MixinAsm.java's names).
EXTRAS_PACKAGE = ("com/llamalad7/mixinextras", "com/arcticlauncher/shadow/mixinextras")
EXTRAS_ASM = {
    "lib": "org/spongepowered/asm/lib",
    "libraries": "org/spongepowered/libraries/org/objectweb/asm",
    "asm": "org/objectweb/asm",
}

MIXIN_CONFIG = "arctic-legacy.mixins.json"
MIXIN_CONFIG_STRICT = "arctic-legacy.strict.mixins.json"

MANIFEST = (
    "Manifest-Version: 1.0\r\n"
    "TweakClass: org.spongepowered.asm.launch.MixinTweaker\r\n"
    "TweakOrder: 0\r\n"
    "MixinConfigs: arctic-legacy.mixins.json\r\n"
    "ForceLoadAsMod: true\r\n"
    "\r\n"
)
# No MixinConfigs here: ArcticTweaker registers the config, once Mixin is there to read it.
MANIFEST_17 = (
    "Manifest-Version: 1.0\r\n"
    "TweakClass: com.arcticlauncher.forge.boot.ArcticTweaker\r\n"
    "TweakOrder: 0\r\n"
    "\r\n"
)
MCMOD_INFO = (
    '[{"modid": "arctic", "name": "Arctic Client", "version": "1.0.0", '
    '"description": "Arctic Launcher\'s client: menus, HUD widgets, friends and more.", '
    '"url": "https://arcticlauncher.com", "authorList": ["Arctic Launcher contributors"]}]\n'
)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def download(url, tries=5):
    """GET url, retrying 429/5xx/timeouts/connection errors with exponential backoff (honors Retry-After)."""
    for attempt in range(1, tries + 1):
        request = urllib.request.Request(url, headers={"User-Agent": "arctic-launcher-build"})
        delay = min(2 ** attempt, 60)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.read()
        except urllib.error.HTTPError as e:
            if e.code != 429 and e.code < 500:
                raise
            retry_after = e.headers.get("Retry-After") if e.headers else None
            if retry_after and retry_after.strip().isdigit():
                delay = min(int(retry_after), 120)
            reason = f"HTTP {e.code}"
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            reason = str(e)
        if attempt == tries:
            sys.exit(f"download failed after {tries} tries ({reason}): {url}")
        print(f"  {reason}; retrying in {delay}s ({attempt}/{tries})", flush=True)
        time.sleep(delay)


def fetch(name):
    url, expected = DOWNLOADS[name]
    CACHE.mkdir(parents=True, exist_ok=True)
    path = CACHE / name
    if not path.exists():
        print(f"downloading {name}", flush=True)
        for attempt in range(3):
            data = download(url)
            if hashlib.sha256(data).hexdigest() == expected or attempt == 2:
                break
            print("  checksum mismatch (truncated download?); retrying", flush=True)
        tmp = path.with_name(path.name + ".part")
        tmp.write_bytes(data)
        tmp.replace(path)
    if sha256(path) != expected:
        path.unlink()
        sys.exit(f"{name} does not match its pinned SHA-256 (removed from the cache; run again to download it fresh). "
                 f"If the file really changed, check it and update DOWNLOADS in build_forge.py.")
    return path


def run(command, **kwargs):
    result = subprocess.run(command, capture_output=True, text=True, **kwargs)
    if result.returncode != 0:
        sys.exit(f"{' '.join(map(str, command[:3]))} failed:\n{result.stdout[-3000:]}{result.stderr[-3000:]}")
    return result


def first(pattern):
    found = sorted(p for p in GRADLE_CACHE.glob(pattern) if not p.name.endswith(".backup"))
    if not found:
        sys.exit(f"not in Gradle's cache: {pattern} (build the version's Legacy Fabric target once: python mod/build.py 1.8.9 1.7.10)")
    return found[0]


def libraries(mc):
    """Jars the game's classes need to resolve against (hierarchy lookups while remapping)."""
    netty, guava = {"1.8.9": ("4.0.23.Final", "17.0"), "1.7.10": ("4.0.10.Final", "15.0")}[mc]
    patterns = [
        f"modules-2/files-2.1/io.netty/netty-all/{netty}/*/netty-all-{netty}.jar",
        "modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl/2.9.4*/*/lwjgl-*.jar",
        "modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl_util/2.9.4*/*/lwjgl_util-*.jar",
        f"modules-2/files-2.1/com.google.guava/guava/{guava}/*/guava-{guava}.jar",
        "modules-2/files-2.1/com.google.code.gson/gson/2.2.4/*/gson-2.2.4.jar",
    ]
    return [first(p) for p in patterns]


def rename_in_class(data, renames):
    """A class file with package prefixes renamed in every constant that names a class, a descriptor or a string
    (what a Gradle shadow relocation does): the constant pool's text entries, in both a/b and a.b spelling."""
    pairs = [(a.encode(), b.encode()) for old, new in renames for a, b in ((old, new), (old.replace("/", "."), new.replace("/", ".")))]
    # Entry sizes after the tag byte (JVMS 4.4); 5 and 6 (long, double) take two numbers.
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    count = int.from_bytes(data[8:10], "big")
    out, at, number = [data[:10]], 10, 1
    while number < count:
        tag = data[at]
        if tag == 1:
            end = at + 3 + int.from_bytes(data[at + 1:at + 3], "big")
            text = data[at + 3:end]
            for old, new in pairs:
                # Not inside a longer package name ("x/org/objectweb/asm").
                text = re.sub(rb"(?<![\w/.])(L?)" + re.escape(old) + rb"(?![\w])|(?<=L)" + re.escape(old) + rb"(?![\w])",
                              lambda m: (m.group(1) or b"") + new, text)
            out.append(b"\x01" + len(text).to_bytes(2, "big") + text)
        else:
            end = at + 1 + sizes[tag]
            out.append(data[at:end])
        number += 2 if tag in (5, 6) else 1
        at = end
    out.append(data[at:])
    return b"".join(out)


def nested_jar(entries, version):
    """The bytes of a jar holding entries (name -> bytes): not compressed, so the pack's LZMA sees the files (the three
    MixinExtras builds are nearly the same), with fixed dates, so it is the same every time. It has a manifest because LaunchWrapper gives the classes of a jar
    without one no package, which MixinExtras asks for."""
    manifest = f"Manifest-Version: 1.0\r\nImplementation-Version: {version}\r\n\r\n".encode()
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_STORED) as z:
        for name, data in [("META-INF/MANIFEST.MF", manifest), *sorted(entries.items())]:
            z.writestr(zipfile.ZipInfo(name), data)
    return buffer.getvalue()


def mixin_17(jar):
    """UniMixins' Mixin without what only its own mod and the compiler plugin use. Its manifest goes too: it names
    UniMixins' FML plugin and makes the jar a mod."""
    with zipfile.ZipFile(jar) as src:
        return {
            i.filename: src.read(i) for i in src.infolist()
            if not i.is_dir() and (
                i.filename.startswith(("org/spongepowered/asm/", "org/spongepowered/include/", "org/spongepowered/libraries/", "LICENSE"))
                or i.filename in MIXIN_SERVICES)
        }


def extras_17(jar, asm, plugin):
    """MixinExtras in Arctic's package, and Arctic's Mixin plugin (compiled against UniMixins' ASM), both against the
    ASM in package asm."""
    renames = [EXTRAS_PACKAGE, *([("org/objectweb/asm", asm)] if asm != "org/objectweb/asm" else [])]
    out = {}
    with zipfile.ZipFile(jar) as src:
        for info in src.infolist():
            if info.filename.startswith("LICENSE"):
                out[info.filename] = src.read(info)
            elif info.filename.startswith(EXTRAS_PACKAGE[0] + "/") and info.filename.endswith(".class"):
                out[info.filename.replace(EXTRAS_PACKAGE[0], EXTRAS_PACKAGE[1], 1)] = rename_in_class(src.read(info), renames)
    out["com/arcticlauncher/legacy/forge/Forge17MixinPlugin.class"] = rename_in_class(plugin, [(EXTRAS_ASM["lib"], asm)])
    return out


def compile_java(sources, out, classpath):
    out.mkdir(parents=True, exist_ok=True)
    files = [str(p) for p in sources]
    run(["javac", "--release", "8", "-nowarn", "-d", str(out), "-cp", ";".join(map(str, classpath))
         if sys.platform == "win32" else ":".join(map(str, classpath)), *files])


def build(mc):
    forge17 = mc == "1.7.10"
    suffix = "-1.7.10" if forge17 else ""
    forge_jar = fetch(f"forge-universal{suffix}.jar")
    srg_zip = fetch(f"mcp-srg{suffix}.zip")
    remapper_jar = fetch("tiny-remapper.jar")
    mixin_jar = fetch("unimixins-mixin-0.3.2.jar" if forge17 else "mixin-0.2.0+mixin.0.8.7.jar")
    extras_jar = fetch("mixinextras-common-0.3.5.jar")
    licenses = {n: fetch(n).read_bytes() for n in (() if forge17 else ("LICENSE_EssentialLoader",))}
    licenses["LICENSE_Guava"] = fetch("LICENSE_Guava").read_bytes()
    licenses["NOTICE"] = (HERE / ("NOTICE-1.7.10" if forge17 else "NOTICE")).read_bytes()

    sys.path.insert(0, str(HERE))
    import mappings
    yarn_name = f"net.legacyfabric.yarn.{mc.replace('.', '_')}.{YARN_BUILD[mc]}"
    yarn = first(f"fabric-loom/{mc}/{yarn_name}/mappings.tiny")
    tiny = CACHE / f"named-to-srg{suffix}.tiny"
    mappings.compose(yarn, srg_zip, tiny)

    # 1. The Forge flavour of the legacy build, in Yarn names.
    gradlew = MOD / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    flags = [a for a in sys.argv[1:] if a not in FORGE]
    run([str(gradlew), "-p", "versions/legacy", "build", "-q", f"-Pminecraft_version={mc}", f"-Pcovers={mc}",
         "-Pforge=true", f"-Pforge_jar={forge_jar.as_posix()}", *flags, "-PchatcopyDev=false"], cwd=MOD)
    dev_jar = MOD / f"versions/legacy/build/devlibs/arctic-forge-{mc}-1.0.0-dev.jar"

    # 2. Remap Yarn -> SRG.
    tool_classes = CACHE / "remap-classes"
    compile_java([HERE / "tool" / "Remap.java"], tool_classes, [remapper_jar])
    named_mc = first(f"fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-legacy-intermediary-1-v2/"
                     f"{mc}-{yarn_name}/*.jar")
    sep = ";" if sys.platform == "win32" else ":"
    remapped = CACHE / f"arctic-srg{suffix}.jar"
    # Tiny Remapper updates an existing zip, retaining removed development classes.
    remapped.unlink(missing_ok=True)
    run(["java", "-cp", sep.join([str(remapper_jar), str(tool_classes)]), "Remap", str(dev_jar), str(remapped),
         str(tiny), "named", "srg", str(named_mc), *map(str, libraries(mc))])

    # 3. Stand-ins for the Fabric Loader calls (1.7.10's FML has another package name).
    own_classes = CACHE / f"shim-classes{suffix}"
    shutil.rmtree(own_classes, ignore_errors=True)
    shim_sources = sorted((HERE / "shim").rglob("*.java"))
    if forge17:
        moved = CACHE / "shim-sources-1.7.10"
        shutil.rmtree(moved, ignore_errors=True)
        for i, path in enumerate(shim_sources):
            shim_sources[i] = moved / path.relative_to(HERE / "shim")
            shim_sources[i].parent.mkdir(parents=True, exist_ok=True)
            text = path.read_text(encoding="utf-8")
            shim_sources[i].write_text(text.replace("net.minecraftforge.fml.", "cpw.mods.fml.").replace('"1.8.9"', f'"{mc}"'),
                                       encoding="utf-8")
    compile_java(shim_sources, own_classes, [forge_jar])
    nested = {}
    if forge17:
        nested["META-INF/arctic/mixin.jar"] = nested_jar(mixin_17(mixin_jar), "0.15.6+mixin.0.8.7")
        launchwrapper = fetch("launchwrapper-1.12.jar")
        log4j = fetch("log4j-api-2.0-beta9.jar")
        compile_java(sorted((HERE / "boot17").rglob("*.java")), own_classes, [forge_jar, launchwrapper, log4j])
        plugin_classes = CACHE / "boot-plugin-1.7.10"
        compile_java(sorted((HERE / "boot17-plugin").rglob("*.java")), plugin_classes, [mixin_jar, launchwrapper, log4j])
        plugin = (plugin_classes / "com/arcticlauncher/legacy/forge/Forge17MixinPlugin.class").read_bytes()
        for name, asm in EXTRAS_ASM.items():
            nested[f"META-INF/arctic/mixinextras-{name}.jar"] = nested_jar(extras_17(extras_jar, asm, plugin), "0.3.5")

    # 4. Pack.
    DIST.mkdir(exist_ok=True)
    out = DIST / f"arctic-forge-{mc}.jar"
    seen = set()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("META-INF/MANIFEST.MF", MANIFEST_17 if forge17 else MANIFEST)
        # 1.7.10's names its game: the launcher tells the builds apart by it.
        z.writestr("mcmod.info", MCMOD_INFO.replace('"url"', '"mcversion": "1.7.10", "url"') if forge17 else MCMOD_INFO)
        seen.update({"META-INF/MANIFEST.MF", "mcmod.info"})

        def add(name, data):
            if name not in seen and not name.endswith("/"):
                seen.add(name)
                z.writestr(name, data)

        for name, data in licenses.items():
            add(name, data)
        add("LICENSE_GPL-3.0", (MOD.parent / "LICENSE").read_bytes())
        with zipfile.ZipFile(remapped) as src:
            for info in src.infolist():
                # Fabric's own metadata and signature files have no use on Forge.
                if info.filename == "fabric.mod.json" or info.filename.startswith("META-INF/"):
                    continue
                data = src.read(info)
                if forge17 and info.filename.endswith(".class"):
                    data = rename_in_class(data, [EXTRAS_PACKAGE])
                elif forge17 and info.filename == MIXIN_CONFIG:
                    # Every hook is required in the strict config; in a modpack, where another mod may have taken a
                    # hook's place, a missing one must not stop the game (ArcticTweaker picks, the plugin logs it).
                    add(MIXIN_CONFIG_STRICT, data)
                    config = json.loads(data)
                    config["injectors"]["defaultRequire"] = 0
                    data = (json.dumps(config, indent=2) + "\n").encode()
                add(info.filename, data)
        for path in sorted(own_classes.rglob("*.class")):
            add(path.relative_to(own_classes).as_posix(), path.read_bytes())
        for name, data in nested.items():
            add(name, data)
        if not forge17:
            add_mixin(add, mixin_jar, extras_jar)
    print(f"wrote {out} ({out.stat().st_size // 1024} KiB)")


def add_mixin(add, mixin_jar, extras_jar):
    """1.8.9: Mixin and MixinExtras loose in the jar, as every 1.8.9 mod that uses them has them."""
    with zipfile.ZipFile(mixin_jar) as src:
        missing = MIXIN_SERVICES - set(src.namelist())
        if missing:
            sys.exit(f"the jar lacks Mixin's service registrations: {sorted(missing)}")
        for info in src.infolist():
            # The launcher supplies ASM 5.2 on the classpath. Keep the
            # patched Mixin and its relocated runtime classes from the jar.
            if info.filename.startswith(("org/spongepowered/", "mixin", "gg/essential/", "LICENSE")):
                add(info.filename, src.read(info))
            # Mixin finds its launch service through these registrations: without them the game
            # stops at "ServiceNotAvailableError: No mixin host service is available". (Its signature
            # files stay out: they would not match a repacked jar.)
            elif info.filename in MIXIN_SERVICES:
                add(info.filename, src.read(info))
    with zipfile.ZipFile(extras_jar) as src:
        for info in src.infolist():
            if info.filename.startswith(("com/llamalad7/", "LICENSE")):
                add(info.filename, src.read(info))


if __name__ == "__main__":
    for version in [a for a in sys.argv[1:] if a in FORGE] or list(FORGE):
        build(version)
