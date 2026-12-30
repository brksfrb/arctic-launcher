"""Check the Forge 1.16.5 jar's mixin hooks against Forge 36.2.34 bytecode.

Usage (JDK on JAVA_HOME):  python mod/forge/check_forge_1165.py [jar]
Default jar: mod/dist/arctic-forge-1.16.5.jar
Run after build_forge_1165.py. Exit code 1 on any problem.

Forge 1.16.5 recompiles some patched classes, so vanilla SRG synthetic names
(func_222123_a_, func_228049_a_, ...) are not the runtime names. Mixin 0.8.4
also rejects some static/instance handler combinations. This check loads the
SRG client, overlays Forge's binpatched classes, and verifies every mixin in
arctic.mixins.json against that runtime.
"""
import hashlib
import os
import subprocess
import sys
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
MOD = HERE.parent
CACHE = MOD / "build" / "forge-cache-1165"
DIST = MOD / "dist"
MC = "1.16.5"
FORGE = "1.16.5-36.2.34"

DOWNLOADS = {
    "minecraft-1.16.5-client.jar": (
        (
            "https://piston-data.mojang.com/v1/objects/37fd3c903861eeff3bc24b71eed48f828b5269c8/client.jar",
        ),
        "00b5ebbc33e95ea88c1ab80601599c9827e9aa861d93ccc2cfcbbfd996e86263",
    ),
    "forge-1.16.5-36.2.34-installer.jar": (
        (
            f"https://maven.minecraftforge.net/net/minecraftforge/forge/{FORGE}/forge-{FORGE}-installer.jar",
            f"https://maven.creeperhost.net/net/minecraftforge/forge/{FORGE}/forge-{FORGE}-installer.jar",
        ),
        "53b73dbbcc486f38726e76ce923b13381044984c83c762847c7193340f97130f",
    ),
    "mcp_config-1.16.5.zip": (
        (
            "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp_config/1.16.5-20210115.111550/mcp_config-1.16.5-20210115.111550.zip",
            "https://maven.creeperhost.net/de/oceanlabs/mcp/mcp_config/1.16.5-20210115.111550/mcp_config-1.16.5-20210115.111550.zip",
        ),
        "80216a0f4ae79d81a5e11ceccaa97582a1f6a2cf079b7703b88a99a26547b342",
    ),
    "installertools-1.2.6.jar": (
        (
            "https://maven.minecraftforge.net/net/minecraftforge/installertools/1.2.6/installertools-1.2.6.jar",
            "https://maven.creeperhost.net/net/minecraftforge/installertools/1.2.6/installertools-1.2.6.jar",
        ),
        None,
    ),
    "jarsplitter-1.1.4.jar": (
        (
            "https://maven.minecraftforge.net/net/minecraftforge/jarsplitter/1.1.4/jarsplitter-1.1.4.jar",
            "https://maven.creeperhost.net/net/minecraftforge/jarsplitter/1.1.4/jarsplitter-1.1.4.jar",
        ),
        None,
    ),
    "SpecialSource-1.8.5-shaded.jar": (
        ("https://repo1.maven.org/maven2/net/md-5/SpecialSource/1.8.5/SpecialSource-1.8.5-shaded.jar",),
        None,
    ),
    "SpecialSource-1.10.0-shaded.jar": (
        (
            "https://maven.minecraftforge.net/net/md-5/SpecialSource/1.10.0/SpecialSource-1.10.0-shaded.jar",
            "https://maven.creeperhost.net/net/md-5/SpecialSource/1.10.0/SpecialSource-1.10.0-shaded.jar",
            "https://repo1.maven.org/maven2/net/md-5/SpecialSource/1.10.0/SpecialSource-1.10.0-shaded.jar",
        ),
        None,
    ),
    "binarypatcher-1.0.12.jar": (
        (
            "https://maven.minecraftforge.net/net/minecraftforge/binarypatcher/1.0.12/binarypatcher-1.0.12.jar",
            "https://maven.creeperhost.net/net/minecraftforge/binarypatcher/1.0.12/binarypatcher-1.0.12.jar",
        ),
        "84672ef03a51325cd50aa22a141d3302c4f25915f8bd9188c927ae4308dab4ac",
    ),
    "srgutils-0.4.3.jar": (
        (
            "https://maven.minecraftforge.net/net/minecraftforge/srgutils/0.4.3/srgutils-0.4.3.jar",
            "https://maven.creeperhost.net/net/minecraftforge/srgutils/0.4.3/srgutils-0.4.3.jar",
        ),
        None,
    ),
    "jopt-simple-5.0.4.jar": (("https://repo1.maven.org/maven2/net/sf/jopt-simple/jopt-simple/5.0.4/jopt-simple-5.0.4.jar",), None),
    "gson-2.8.7.jar": (("https://repo1.maven.org/maven2/com/google/code/gson/gson/2.8.7/gson-2.8.7.jar",), None),
    "asm-9.1.jar": (("https://repo1.maven.org/maven2/org/ow2/asm/asm/9.1/asm-9.1.jar",), None),
    "asm-commons-9.1.jar": (("https://repo1.maven.org/maven2/org/ow2/asm/asm-commons/9.1/asm-commons-9.1.jar",), None),
    "asm-tree-9.1.jar": (("https://repo1.maven.org/maven2/org/ow2/asm/asm-tree/9.1/asm-tree-9.1.jar",), None),
    "guava-20.0.jar": (("https://repo1.maven.org/maven2/com/google/guava/guava/20.0/guava-20.0.jar",), None),
    "commons-io-2.4.jar": (("https://repo1.maven.org/maven2/commons-io/commons-io/2.4/commons-io-2.4.jar",), None),
    "lzma-java-1.3.jar": (("https://repo1.maven.org/maven2/com/github/jponge/lzma-java/1.3/lzma-java-1.3.jar",), None),
    "javaxdelta-2.0.1.jar": (
        (
            "https://maven.minecraftforge.net/com/nothome/javaxdelta/2.0.1/javaxdelta-2.0.1.jar",
            "https://maven.creeperhost.net/com/nothome/javaxdelta/2.0.1/javaxdelta-2.0.1.jar",
            "https://repo1.maven.org/maven2/com/nothome/javaxdelta/2.0.1/javaxdelta-2.0.1.jar",
        ),
        None,
    ),
}


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def fetch(name):
    urls, expected = DOWNLOADS[name]
    CACHE.mkdir(parents=True, exist_ok=True)
    path = CACHE / name
    if path.exists() and (expected is None or sha256(path) == expected):
        return path
    print(f"downloading {name}", flush=True)
    last = None
    data = None
    for url in urls:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "arctic-launcher-build"})
            with urllib.request.urlopen(req, timeout=60) as r:
                data = r.read()
            break
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            last = e
            print(f"  {url} failed ({e})", flush=True)
    if data is None:
        sys.exit(f"download failed: {name}: {last}")
    tmp = path.with_name(path.name + ".part")
    tmp.write_bytes(data)
    tmp.replace(path)
    if expected and sha256(path) != expected:
        path.unlink()
        sys.exit(f"{name} does not match its pinned SHA-256")
    return path


def java():
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / "java") if home else "java"


def javac():
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / "javac") if home else "javac"


def run(cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"{' '.join(map(str, cmd[:4]))} failed:\n{r.stdout[-3000:]}{r.stderr[-3000:]}")
    return r


def prepare_runtime():
    """Build the SRG client and overlay Forge 36.2.34 binpatches, matching a real install."""
    srg = CACHE / "client-srg-1.16.5.jar"
    patched = CACHE / "client-patched-36.2.34.jar"
    if srg.exists() and patched.exists():
        return srg, patched
    client = fetch("minecraft-1.16.5-client.jar")
    installer = fetch("forge-1.16.5-36.2.34-installer.jar")
    mcp = fetch("mcp_config-1.16.5.zip")
    installertools = fetch("installertools-1.2.6.jar")
    jarsplitter = fetch("jarsplitter-1.1.4.jar")
    ss18 = fetch("SpecialSource-1.8.5-shaded.jar")
    ss110 = fetch("SpecialSource-1.10.0-shaded.jar")
    patcher = fetch("binarypatcher-1.0.12.jar")
    srgutils = fetch("srgutils-0.4.3.jar")
    jopt = fetch("jopt-simple-5.0.4.jar")
    gson = fetch("gson-2.8.7.jar")
    asm = fetch("asm-9.1.jar")
    asm_commons = fetch("asm-commons-9.1.jar")
    asm_tree = fetch("asm-tree-9.1.jar")
    guava = fetch("guava-20.0.jar")
    commons_io = fetch("commons-io-2.4.jar")
    lzma = fetch("lzma-java-1.3.jar")
    javaxdelta = fetch("javaxdelta-2.0.1.jar")

    mappings = CACHE / "mcp-mappings-1.16.5.txt"
    if not mappings.exists():
        cp = os.pathsep.join(map(str, [installertools, ss110, jopt, gson, srgutils, asm, asm_commons, asm_tree, guava]))
        run([java(), "-cp", cp, "net.minecraftforge.installertools.ConsoleTool",
             "--task", "MCP_DATA", "--input", str(mcp), "--output", str(mappings), "--key", "mappings"])

    slim = CACHE / "client-slim-1.16.5.jar"
    extra = CACHE / "client-extra-1.16.5.jar"
    if not slim.exists():
        cp = os.pathsep.join(map(str, [jarsplitter, jopt, srgutils]))
        run([java(), "-cp", cp, "net.minecraftforge.jarsplitter.ConsoleTool",
             "--input", str(client), "--slim", str(slim), "--extra", str(extra), "--srg", str(mappings)])

    if not srg.exists():
        run([java(), "-cp", str(ss18), "net.md_5.specialsource.SpecialSource",
             "--in-jar", str(slim), "--out-jar", str(srg), "--srg-in", str(mappings)])

    binpatch = CACHE / "client-binpatch-36.2.34.lzma"
    if not binpatch.exists():
        with zipfile.ZipFile(installer) as z:
            binpatch.write_bytes(z.read("data/client.lzma"))

    if not patched.exists():
        cp = os.pathsep.join(map(str, [patcher, commons_io, guava, jopt, lzma, javaxdelta]))
        run([java(), "-cp", cp, "net.minecraftforge.binarypatcher.ConsoleTool",
             "--clean", str(srg), "--output", str(patched), "--apply", str(binpatch)])
    return srg, patched


def extract_forge_jar(installer):
    out = CACHE / f"forge-{FORGE}.jar"
    if out.exists():
        return out
    with zipfile.ZipFile(installer) as z:
        name = f"maven/net/minecraftforge/forge/{FORGE}/forge-{FORGE}.jar"
        if name in z.namelist():
            out.write_bytes(z.read(name))
            return out
    return None


def main():
    jar = Path(sys.argv[1]) if len(sys.argv) > 1 else DIST / f"arctic-forge-{MC}.jar"
    if not jar.exists():
        sys.exit(f"build the Forge 1.16.5 jar first (python3 mod/forge/build_forge_1165.py): {jar} missing")
    remapper = MOD / "build" / "forge-cache" / "tiny-remapper.jar"
    if not remapper.exists():
        sys.exit(f"tiny-remapper missing ({remapper}); build the Forge jar first")
    srg, patched = prepare_runtime()
    forge_jar = extract_forge_jar(fetch("forge-1.16.5-36.2.34-installer.jar"))
    classes = CACHE / "check-classes"
    classes.mkdir(parents=True, exist_ok=True)
    run([javac(), "-cp", str(remapper), "-d", str(classes), str(HERE / "tool" / "CheckMixins1165.java")])
    cmd = [java(), "-cp", os.pathsep.join([str(classes), str(remapper)]), "CheckMixins1165",
           str(jar), str(srg), str(patched)]
    if forge_jar:
        cmd.append(str(forge_jar))
    r = subprocess.run(cmd)
    sys.exit(r.returncode)


if __name__ == "__main__":
    main()
