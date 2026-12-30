"""Check the Arctic Client for every target in targets.json without starting the game.

Usage (from anywhere, JDK 25 on JAVA_HOME):  python mod/check.py [version ...] [--offline]
(forge-1.8.9 and forge-1.16.5 are versions too: each Forge jar is built and its mixin hooks checked.)

For each target: compile it (with its preprocessed sources and expanded
mixin config) and check every mixin hook against that version's game jar
(versions/fabric/mixcheck.py; versions/legacy/mixcheck.py for 1.7.10-1.12.2). A shared change that breaks
an old version fails here, long before anyone launches it. Exit code 1 if any
target fails.
"""
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

MOD = Path(__file__).resolve().parent
# Extra Gradle flags ("--offline", when a Maven is refusing Gradle); ARCTIC_GRADLE_FLAGS adds more (--stacktrace).
OFFLINE = os.environ.get("ARCTIC_GRADLE_FLAGS", "").split()
GRADLEW = MOD / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
MIXCHECK = MOD / "versions" / "fabric" / "mixcheck.py"
LEGACY_MIXCHECK = MOD / "versions" / "legacy" / "mixcheck.py"
# The Forge flavour of 1.8.9 is a target of its own (not in targets.json): same sources, remapped to Forge's names.
FORGE = "forge-1.8.9"
FORGE_1165 = "forge-1.16.5"


DEPENDENCY_ERROR = re.compile(
    r"Could not find .*\.jar|Could not resolve all (?:artifacts|files|dependencies)"
    r"|Could not (?:find|resolve) [^\s:]+:[^\s:]+:\S+|could not resolve plugin artifact"
)
OFFLINE_CACHE_MISS = re.compile(
    r"No cached .* available for offline mode"
    r"|Failed (?:to )?download (?:https?://\S+ )?after \d+ attempts"
    r"|Unable to download \S+ in offline mode"  # Loom 1.19+ includes the URL
    r"|Failed to setup Minecraft, .*Failed (?:to )?download"
)


def run_gradle(cmd):
    run = subprocess.run(
        cmd, cwd=MOD, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, errors="replace",
    )
    print(run.stdout, end="", flush=True)
    return run


def gradle(cmd):
    """Prefer a restored cache and retry online dependency failures in CI."""
    if os.environ.get("GITHUB_ACTIONS") != "true" or "--offline" in cmd:
        return run_gradle(cmd)

    if os.environ.get("ARCTIC_GRADLE_WARM_CACHE") == "true":
        print("== trying Gradle offline with the restored cache", flush=True)
        run = run_gradle([*cmd, "--offline"])
        if run.returncode == 0 or not (DEPENDENCY_ERROR.search(run.stdout) or OFFLINE_CACHE_MISS.search(run.stdout)):
            return run
        print("== offline dependency resolution failed; trying Gradle online", flush=True)

    run = run_gradle(cmd)
    for delay in (60, 180):
        if run.returncode == 0 or not DEPENDENCY_ERROR.search(run.stdout):
            break
        print(f"== dependency resolution failed; retrying in {delay}s", flush=True)
        time.sleep(delay)
        run = run_gradle(cmd)
    return run


def check(target):
    version = target["build"]
    project = target.get("project", "fabric")
    covers = ",".join(target["covers"])
    print(f"== {version} ({project})", flush=True)
    compiled = gradle(
        [str(GRADLEW), *OFFLINE, "-p", f"versions/{project}", "compileJava", "processResources", *(["remapJar"] if project == "fabric13" else []), *(["-q"] if "--info" not in OFFLINE else []),
         f"-Pminecraft_version={version}", f"-Pcovers={covers}"],
    )
    if compiled.returncode != 0:
        if os.environ.get("GITHUB_ACTIONS") == "true":
            # Make dependency/compile failures readable from the check annotations too.
            # Logs require a GitHub login even for a public repository.
            detail = compiled.stdout[-12000:].replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
            print(f"::error title=Gradle build failed ({version})::{detail}", flush=True)
        return f"{version}: does not compile"
    if project in ("fabric", "fabric13") and subprocess.run([sys.executable, str(MIXCHECK), version]).returncode != 0:
        return f"{version}: mixin problems"
    if project == "legacy" and subprocess.run([sys.executable, str(LEGACY_MIXCHECK), version]).returncode != 0:
        return f"{version}: mixin problems"
    return None


def check_forge():
    """Build the Forge 1.8.9 jar (that compiles the Forge flavour and remaps it) and check its mixin hooks."""
    print(f"== {FORGE}", flush=True)
    if subprocess.run([sys.executable, str(MOD / "forge" / "build_forge.py"), *OFFLINE], cwd=MOD).returncode != 0:
        return f"{FORGE}: does not build"
    if subprocess.run([sys.executable, str(MOD / "forge" / "check_forge.py")]).returncode != 0:
        return f"{FORGE}: mixin problems"
    return None


def check_forge_1165():
    """Build the Forge 1.16.5 jar and check every mixin target against Forge 36.2.34 bytecode."""
    print(f"== {FORGE_1165}", flush=True)
    if subprocess.run([sys.executable, str(MOD / "forge" / "build_forge_1165.py"), *OFFLINE], cwd=MOD).returncode != 0:
        return f"{FORGE_1165}: does not build"
    if subprocess.run([sys.executable, str(MOD / "forge" / "check_forge_1165.py")]).returncode != 0:
        return f"{FORGE_1165}: mixin problems"
    return None


def main():
    targets = json.loads((MOD / "targets.json").read_text(encoding="utf-8"))
    if "--offline" in sys.argv:
        OFFLINE.append("--offline")
    wanted = {a for a in sys.argv[1:] if a != "--offline"}
    unknown = wanted - {t["build"] for t in targets} - {FORGE, FORGE_1165}
    if unknown:
        sys.exit(f"not in targets.json: {', '.join(sorted(unknown))}")
    failures = [f for f in (check(t) for t in targets if not wanted or t["build"] in wanted) if f]
    if not wanted or FORGE in wanted:
        failures += [f for f in [check_forge()] if f]
    if not wanted or FORGE_1165 in wanted:
        failures += [f for f in [check_forge_1165()] if f]
    for failure in failures:
        print(f"FAILED {failure}")
    print("all targets OK" if not failures else f"{len(failures)} target(s) failed")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
