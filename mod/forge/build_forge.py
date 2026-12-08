"""Build the Arctic Client for Forge 1.8.9.

Usage (JDK on JAVA_HOME):  python mod/forge/build_forge.py [--offline]
Writes mod/dist/arctic-forge-1.8.9.jar.

The client is written against Yarn names for Legacy Fabric. Forge 1.8.9 runs mods against SRG names
(net/minecraft/client/Minecraft, func_71410_x...), so the Forge flavour of the legacy build (gradle
-Pforge=true: loader-specific mixins are replaced) is remapped Yarn -> SRG with
tiny-remapper, mixin annotations included, then packed with:
  - a few stand-in classes for the Fabric Loader calls the client makes (forge/shim),
  - Essential's build of Sponge Mixin for legacy Forge (with relocated Guava), and MixinExtras,
  - a manifest that makes Forge load the jar as a mod and Mixin read arctic-legacy.mixins.json.
Everything downloaded is kept under mod/build/forge-cache.
"""
import hashlib
import os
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
MC = "1.8.9"
FORGE = "1.8.9-11.15.1.2318-1.8.9"
GRADLE_CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
YARN_BUILD = "1.8.9+build.604-v2"

# name: (url, SHA-256). Checked on download and on every use of the cached file, because the Mixin classes
# and services below end up inside the jar players run.
DOWNLOADS = {
    "forge-universal.jar": (
        f"https://maven.minecraftforge.net/net/minecraftforge/forge/{FORGE}/forge-{FORGE}-universal.jar",
        "596512ad5f12f95d8a3170321543d4455d23b8fe649c68580c5f828fe74f6668",
    ),
    "mcp-srg.zip": (
        "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp/1.8.9/mcp-1.8.9-srg.zip",
        "ea6fdd37e68569a378fd149b0ab7cfede1de7fa3e794f4ed81f9018366fbdc51",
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

MANIFEST = (
    "Manifest-Version: 1.0\r\n"
    "TweakClass: org.spongepowered.asm.launch.MixinTweaker\r\n"
    "TweakOrder: 0\r\n"
    "MixinConfigs: arctic-legacy.mixins.json\r\n"
    "ForceLoadAsMod: true\r\n"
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
        sys.exit(f"not in Gradle's cache: {pattern} (build the 1.8.9 target once: python mod/build.py 1.8.9)")
    return found[0]


def libraries():
    """Jars the game's classes need to resolve against (hierarchy lookups while remapping)."""
    patterns = [
        "modules-2/files-2.1/io.netty/netty-all/4.0.23.Final/*/netty-all-4.0.23.Final.jar",
        "modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl/2.9.4*/*/lwjgl-*.jar",
        "modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl_util/2.9.4*/*/lwjgl_util-*.jar",
        "modules-2/files-2.1/com.google.guava/guava/17.0/*/guava-17.0.jar",
        "modules-2/files-2.1/com.google.code.gson/gson/2.2.4/*/gson-2.2.4.jar",
    ]
    return [first(p) for p in patterns]


def compile_java(sources, out, classpath):
    out.mkdir(parents=True, exist_ok=True)
    files = [str(p) for p in sources]
    run(["javac", "--release", "8", "-nowarn", "-d", str(out), "-cp", ";".join(map(str, classpath))
         if sys.platform == "win32" else ":".join(map(str, classpath)), *files])


def build():
    forge_jar = fetch("forge-universal.jar")
    srg_zip = fetch("mcp-srg.zip")
    remapper_jar = fetch("tiny-remapper.jar")
    mixin_jar = fetch("mixin-0.2.0+mixin.0.8.7.jar")
    extras_jar = fetch("mixinextras-common-0.3.5.jar")
    licenses = [fetch("LICENSE_EssentialLoader"), fetch("LICENSE_Guava"), HERE / "NOTICE"]

    sys.path.insert(0, str(HERE))
    import mappings
    yarn = first(f"fabric-loom/{MC}/net.legacyfabric.yarn.1_8_9.{YARN_BUILD}/mappings.tiny")
    tiny = CACHE / "named-to-srg.tiny"
    mappings.compose(yarn, srg_zip, tiny)

    # 1. The Forge flavour of the legacy build, in Yarn names.
    gradlew = MOD / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    run([str(gradlew), "-p", "versions/legacy", "build", "-q", f"-Pminecraft_version={MC}", f"-Pcovers={MC}",
         "-Pforge=true", f"-Pforge_jar={forge_jar.as_posix()}", *sys.argv[1:], "-PchatcopyDev=false"], cwd=MOD)
    dev_jar = MOD / f"versions/legacy/build/devlibs/arctic-forge-{MC}-1.0.0-dev.jar"

    # 2. Remap Yarn -> SRG.
    tool_classes = CACHE / "remap-classes"
    compile_java([HERE / "tool" / "Remap.java"], tool_classes, [remapper_jar])
    named_mc = first(f"fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-legacy-intermediary-1-v2/"
                     f"{MC}-net.legacyfabric.yarn.1_8_9.{YARN_BUILD}/*.jar")
    sep = ";" if sys.platform == "win32" else ":"
    remapped = CACHE / "arctic-srg.jar"
    # Tiny Remapper updates an existing zip, retaining removed development classes.
    remapped.unlink(missing_ok=True)
    run(["java", "-cp", sep.join([str(remapper_jar), str(tool_classes)]), "Remap", str(dev_jar), str(remapped),
         str(tiny), "named", "srg", str(named_mc), *map(str, libraries())])

    # 3. Stand-ins for the Fabric Loader calls.
    shim_classes = CACHE / "shim-classes"
    compile_java(sorted((HERE / "shim").rglob("*.java")), shim_classes, [forge_jar])

    # 4. Pack.
    DIST.mkdir(exist_ok=True)
    out = DIST / f"arctic-forge-{MC}.jar"
    seen = set()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("META-INF/MANIFEST.MF", MANIFEST)
        z.writestr("mcmod.info", MCMOD_INFO)
        seen.update({"META-INF/MANIFEST.MF", "mcmod.info"})

        def add(name, data):
            if name not in seen and not name.endswith("/"):
                seen.add(name)
                z.writestr(name, data)

        for notice in licenses:
            add(notice.name, notice.read_bytes())
        add("LICENSE_GPL-3.0", (MOD.parent / "LICENSE").read_bytes())
        with zipfile.ZipFile(remapped) as src:
            for info in src.infolist():
                # Fabric's own metadata and signature files have no use on Forge.
                if info.filename == "fabric.mod.json" or info.filename.startswith("META-INF/"):
                    continue
                add(info.filename, src.read(info))
        for path in sorted(shim_classes.rglob("*.class")):
            add(path.relative_to(shim_classes).as_posix(), path.read_bytes())
        with zipfile.ZipFile(mixin_jar) as src:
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
    with zipfile.ZipFile(out) as packed:
        missing = [name for name in MIXIN_SERVICES if name not in packed.namelist()]
    if missing:
        raise SystemExit(f"the jar lacks Mixin's service registrations: {missing}")
    print(f"wrote {out} ({out.stat().st_size // 1024} KiB)")


if __name__ == "__main__":
    build()
