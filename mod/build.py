"""Build the Arctic Client for every target in targets.json.

Usage (from anywhere, JDK 25 on JAVA_HOME):
    python mod/build.py [version ...] [--jobs N] [--pack] [--offline]
    python mod/build.py [version ...] --scenes-pack OUT.pack
With versions, only those targets are built. Each jar goes to dist/, and
then all of them are packed into dist/arctic-client.pack, which is what the
launcher embeds (and what's committed; the jars themselves aren't).
`--scenes-pack OUT.pack` is for CI game tests only: it builds the listed
versions with the development scenes and self-tests (-Pdevelopment_scenes=true,
which releases never have), keeps those jars under build/scenes-dist and packs
them into OUT.pack. dist/ and the committed pack are left alone, and the
launcher only reads such a pack when built with ARCTIC_DEV_PACK=1.
`--versions "1.8.9 26.2"` is the fast route for testing: only
those targets are built, and every other target in the pack is copied from a base pack
(`--base-pack PATH`; default: mod/dist/arctic-client.pack as on origin/main), so the pack
still holds every version. Name `forge-1.8.9` to rebuild the Forge jar too. Without it,
everything is built. Do the full build as the last step before merging.
`--pack` only packs the jars already in dist/. `--offline` builds from
Gradle's cache (when a Maven is refusing Gradle).

Every target is its own Gradle build (its own Minecraft jar and mappings),
and Gradle won't run two builds in one folder, so up to N (default 3) run
at once, each in a copy of the sources under build/workers/.

The pack: every file of every jar stored once (most are the same in every
version), compressed together with LZMA. It's about a twentieth of the
jars' size; the launcher rebuilds the one jar a game needs from it.
"""
import concurrent.futures
import hashlib
import json
import lzma
import os
import queue
import shutil
import struct
import subprocess
import sys
import time
import zipfile
from pathlib import Path

MOD = Path(__file__).resolve().parent
sys.path.insert(0, str(MOD / "tools"))
import check_mixin_jars  # noqa: E402
DIST = MOD / "dist"
PACK = DIST / "arctic-client.pack"
MAGIC = b"ARCTICPACK1\n"
WORKERS = MOD / "build" / "workers"
# What a worker copy leaves out: build output and things builds don't read.
SKIP = {"build", ".gradle", "dist", "out", "run", ".idea", "tools"}
# Extra Gradle flags ("--offline").
OFFLINE = []
# Set by --scenes-pack: a test-only build with the self-tests compiled in.
SCENES = False


def gradlew(root):
    return str(root / ("gradlew.bat" if sys.platform == "win32" else "gradlew"))


def mirror(src, dst):
    """Make dst's sources match src (build output under dst is kept)."""
    dst.mkdir(parents=True, exist_ok=True)
    wanted = {p.name for p in src.iterdir() if p.name not in SKIP}
    for old in dst.iterdir():
        if old.name not in wanted and old.name not in SKIP:
            shutil.rmtree(old) if old.is_dir() else old.unlink()
    for name in wanted:
        s, d = src / name, dst / name
        if s.is_dir():
            if d.exists() and not d.is_dir():
                d.unlink()
            mirror(s, d)
        elif not d.exists() or d.stat().st_size != s.stat().st_size or d.stat().st_mtime < s.stat().st_mtime:
            shutil.copy2(s, d)


def has_chatcopy_proof(jar):
    """Reject proof helpers and their anonymous/nested classes from releases."""
    forbidden = {"ChatCopyTest", "LegacyChatCopyTest", "ChatCopyProof", "EmoteProof", "PersistentChatProof", "LegacyPersistentChatProof", "ChatHistoryProof", "LegacyChatHistoryProof", "PersistentChatTest", "NametagFontTest", "NametagSharpTest", "LegacyNametagFontTest", "BadgeTest", "LegacyBadgeTest"}
    return any((Path(name).stem.split("$", 1)[0] in forbidden or Path(name).stem.split("$", 1)[0].endswith(("Test", "Proof", "HotbarScrollCheck"))) for name in jar.namelist())


def build_one(root, target):
    version = target["build"]
    covers = ",".join(target["covers"])
    # "fabric" (1.14+, Mojang's names) or "legacy" (Legacy Fabric, 1.13.2 and older).
    project = target.get("project", "fabric")
    started = time.time()
    result = subprocess.run(
        [gradlew(root), *OFFLINE, "-p", f"versions/{project}", "build", *([] if "--info" in OFFLINE else ["-q"]),
         f"-Pminecraft_version={version}", f"-Pcovers={covers}", "-PchatcopyDev=false", *(["-Pdevelopment_scenes=true"] if SCENES else [])],
        cwd=root, capture_output=True, text=True,
    )
    if result.returncode != 0:
        xml_failures = []
        tr_dir = root / f"versions/{project}/build/test-results/test"
        if tr_dir.is_dir():
            for xf in sorted(tr_dir.glob("TEST-*.xml")):
                txt = xf.read_text(errors="replace")
                if 'failures="0"' not in txt or 'errors="0"' not in txt:
                    xml_failures.append(f"--- {xf.name} ---\n{txt[-2000:]}")
        extra = ("\n" + "\n".join(xml_failures)) if xml_failures else ""
        return f"{version} failed:\n{result.stdout[-2500:]}{result.stderr[-2500:]}{extra}"
    built = root / f"versions/{project}/build/libs" / f"arctic-mod-{version}-1.0.0.jar"
    # Release builds must never ship opt-in proof harnesses.
    with zipfile.ZipFile(built) as jar:
        if not SCENES and has_chatcopy_proof(jar):
            return f"{version}: development proof leaked into release jar"
    broken = check_mixin_jars.check_jar(built)
    if broken:
        return f"{version}: mixin config check failed:\n" + "\n".join(broken)
    shutil.copyfile(built, DIST / f"arctic-mod-{version}.jar")
    print(f"== {version} (covers {covers}) in {time.time() - started:.0f}s", flush=True)
    return None


def build(targets, jobs):
    DIST.mkdir(parents=True, exist_ok=True)
    if jobs <= 1 or len(targets) <= 1:
        return [f for f in (build_one(MOD, t) for t in targets) if f]
    roots = queue.Queue()
    for i in range(min(jobs, len(targets))):
        root = WORKERS / f"w{i}"
        mirror(MOD, root)
        roots.put(root)

    def run(target):
        root = roots.get()
        try:
            return build_one(root, target)
        finally:
            roots.put(root)

    with concurrent.futures.ThreadPoolExecutor(max_workers=roots.qsize()) as pool:
        return [f for f in pool.map(run, targets) if f]


def read_pack(raw_pack):
    """The inverse of pack(): {build: [(name, data or None for a folder), ...]}."""
    raw = lzma.decompress(raw_pack)
    if not raw.startswith(MAGIC):
        sys.exit("base pack: not an Arctic pack")
    at = len(MAGIC)
    (n,) = struct.unpack_from("<I", raw, at)
    at += 4
    index = json.loads(raw[at:at + n])
    at += n
    offsets = []
    for size in index["sizes"]:
        offsets.append(at)
        at += size
    return {
        version: [(name, None if k < 0 else raw[offsets[k]:offsets[k] + index["sizes"][k]]) for name, k in entries]
        for version, entries in index["jars"].items()
    }


def base_pack_bytes(path):
    """(bytes, source) of the pack to fill from: --base-pack, else origin/main, else (not in CI)
    the working copy. In CI a missing origin/main is an error: a stale pack must not pass."""
    if path:
        return Path(path).read_bytes(), f"--base-pack {path}"
    shown = subprocess.run(["git", "show", "origin/main:mod/dist/arctic-client.pack"], cwd=MOD, capture_output=True)
    if shown.returncode == 0 and shown.stdout:
        return shown.stdout, "origin/main"
    if os.environ.get("CI"):
        sys.exit("base pack: origin/main is unavailable in CI (fetch it, or pass --base-pack)")
    return PACK.read_bytes(), f"working copy {PACK}"


def select(targets, wanted):
    """Names to build for --versions. An unknown one is an error (a typo must not
    silently build nothing). forge-1.8.9 is a name of its own, not in targets.json."""
    known = {t["build"] for t in targets} | {"forge-1.8.9", "forge-1.16.5"}
    unknown = sorted(set(wanted) - known)
    if unknown:
        sys.exit(f"unknown versions: {' '.join(unknown)}")
    return set(wanted)


def pack(targets, fresh=None, base=None):
    """`fresh`: the builds taken from dist/ (None: every jar there); the rest come from
    `base` (the bytes of an older pack). Layout (before LZMA): MAGIC, u32 index length, the JSON index, then the
    files. Index: {"jars": {build: [[name, file number or -1 for a folder], ...]},
    "sizes": [bytes of each file]}."""
    files, sizes, numbers, jars = [], [], {}, {}
    # The Forge flavour of 1.8.9 (forge/build_forge.py) travels in the pack under its own key.
    built = [(t["build"], DIST / f"arctic-mod-{t['build']}.jar") for t in targets]
    if not SCENES:
        built.append(("forge-1.8.9", DIST / "arctic-forge-1.8.9.jar"))
        built.append(("forge-1.16.5", DIST / "arctic-forge-1.16.5.jar"))
    older = read_pack(base) if base else {}

    def add(name, data):
        if data is None:
            return [name, -1]
        key = hashlib.sha256(data).digest()
        if key not in numbers:
            numbers[key] = len(files)
            files.append(data)
            sizes.append(len(data))
        return [name, numbers[key]]

    for version, path in built:
        if fresh is not None and version not in fresh:
            if version not in older:
                sys.exit(f"{version} is neither built nor in the base pack")
            jars[version] = [add(name, data) for name, data in older[version]]
            continue
        if not path.exists():
            print(f"not packed: {path.name} isn't built")
            continue
        with zipfile.ZipFile(path) as z:
            if not SCENES and has_chatcopy_proof(z):
                sys.exit(f"{version}: development proof cannot be packed for release")
        broken = check_mixin_jars.check_jar(path)
        if broken:
            sys.exit(f"{version}: mixin config check failed:\n" + "\n".join(broken))
        with zipfile.ZipFile(path) as z:
            jars[version] = [add(i.filename, None if i.is_dir() else z.read(i)) for i in z.infolist()]
    index = json.dumps({"jars": jars, "sizes": sizes}, separators=(",", ":"), sort_keys=True).encode()
    raw = MAGIC + struct.pack("<I", len(index)) + index + b"".join(files)
    packed = lzma.compress(raw, format=lzma.FORMAT_ALONE, preset=9 | lzma.PRESET_EXTREME)
    PACK.write_bytes(packed)
    jar_bytes = sum(p.stat().st_size for v, p in built if v in jars and p.exists())
    print(f"packed {len(jars)} jars ({jar_bytes / 1e6:.1f} MB on disk) into {PACK.name}: {len(packed) / 1e6:.2f} MB")


def option_value(args, at):
    """The value after the option at args[at]; a missing one is a usage error."""
    if at + 1 >= len(args) or args[at + 1].startswith("--"):
        sys.exit(f"{args[at]} needs a value")
    return args[at + 1]


def main() -> None:
    global DIST, PACK, SCENES
    targets = json.loads((MOD / "targets.json").read_text(encoding="utf-8"))
    args = sys.argv[1:]
    jobs = 3
    if "--jobs" in args:
        at = args.index("--jobs")
        jobs = int(args[at + 1])
        del args[at:at + 2]
    if "--scenes-pack" in args:
        at = args.index("--scenes-pack")
        out = Path(args[at + 1]).resolve()
        del args[at:at + 2]
        if "--pack" in args or not args:
            sys.exit("--scenes-pack needs the versions to build and cannot be combined with --pack")
        SCENES = True
        DIST = MOD / "build" / "scenes-dist"
        PACK = out
        if DIST.exists():
            shutil.rmtree(DIST)
    base_path = None
    if "--base-pack" in args:
        at = args.index("--base-pack")
        base_path = option_value(args, at)
        del args[at:at + 2]
    versions = []
    if "--versions" in args:
        at = args.index("--versions")
        versions = option_value(args, at).split()
        del args[at:at + 2]
    only_pack = "--pack" in args
    if "--versions" in sys.argv[1:]:
        if SCENES:
            sys.exit("--versions cannot be combined with --scenes-pack")
        if only_pack:
            sys.exit("--versions cannot be combined with --pack")
        if [a for a in args if a not in ("--offline",)]:
            sys.exit("--versions cannot be combined with positional targets: " + " ".join(args))
        if not versions:
            sys.exit("--versions needs at least one version")
    OFFLINE.extend(os.environ.get("ARCTIC_GRADLE_FLAGS", "").split())
    if "--offline" in args:
        OFFLINE.append("--offline")
    wanted = {a for a in args if a not in ("--pack", "--offline")}
    # --versions: build just these, fill the rest of the pack from the base pack.
    partial = select(targets, versions) if versions else None
    base = None
    if partial:
        wanted |= partial
        base, source = base_pack_bytes(base_path)
        print(f"PARTIAL PACK: built {' '.join(sorted(partial))}, rest from {source}", flush=True)
    if base_path and not partial:
        sys.exit("--base-pack only makes sense with --versions")
    if not only_pack:
        chosen = [t for t in targets if not wanted or t["build"] in wanted]
        started = time.time()
        failed = build(chosen, jobs)
        print(f"built {len(chosen) - len(failed)} of {len(chosen)} in {time.time() - started:.0f}s")
        if failed:
            for f in failed:
                print(f, file=sys.stderr)
            sys.exit(1)
        if not SCENES and (not wanted or "forge-1.8.9" in wanted):
            forge = subprocess.run([sys.executable, str(MOD / "forge" / "build_forge.py"), *OFFLINE], cwd=MOD)
            if forge.returncode != 0:
                sys.exit(1)
        if not SCENES and (not wanted or "forge-1.16.5" in wanted):
            forge16 = subprocess.run([sys.executable, str(MOD / "forge" / "build_forge_1165.py"), *OFFLINE], cwd=MOD)
            if forge16.returncode != 0:
                sys.exit(1)
    pack(targets, partial, base)


if __name__ == "__main__":
    main()
