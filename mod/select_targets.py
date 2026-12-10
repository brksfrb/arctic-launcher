"""Which mod targets a pull request needs built (CI, when it isn't ready to merge).

Usage:  git diff --name-only BASE HEAD | python mod/select_targets.py
Prints the builds, space-separated, for build.py --versions (or "all").

Always 1.8.9 and 26.2 (oldest game flavour, newest). Plus every target of a project
whose own folder changed (versions/legacy, versions/fabric13, versions/neoforge). versions/fabric and core
are shared by ~25 targets, so they add nothing beyond the two: the full build runs when
the PR is ready (label "ready", not a draft) and on main. A change to the build itself
(build.py, targets.json, gradle/) selects "all".
"""
import json
import sys
from pathlib import Path

MOD = Path(__file__).resolve().parent
ALWAYS = ["1.8.9", "26.2"]
EVERYTHING = ("mod/build.py", "mod/targets.json", "mod/gradle/", "mod/gradlew")


def select(targets, changed):
    if any(f.startswith(EVERYTHING) for f in changed):
        return "all"
    forge = any(f.startswith("mod/forge/") for f in changed)
    projects = {p for f in changed for p in ("legacy", "fabric13") if f.startswith(f"mod/versions/{p}/")}
    chosen = {t["build"] for t in targets if t.get("project", "fabric") in projects} | set(ALWAYS)
    names = [t["build"] for t in targets if t["build"] in chosen]
    if any(f.startswith("mod/versions/neoforge/") for f in changed):
        names += [f"neoforge-{t['build']}" for t in targets if "neoforge" in t]
    return " ".join(names + (["forge-1.8.9"] if forge else []))


if __name__ == "__main__":
    targets = json.loads((MOD / "targets.json").read_text(encoding="utf-8"))
    print(select(targets, [line.strip() for line in sys.stdin if line.strip()]))
