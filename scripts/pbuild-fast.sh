#!/usr/bin/env bash
# Proposal: the operator's personal Windows test build, faster.
#   scripts/pbuild-fast.sh BRANCH NAME        -> /home/claude/out/NAME-personal.exe
# Differences from the old script:
#  - the mod pack builds only $PACK_VERSIONS (default "1.8.9 26.2"); every other version is copied
#    from origin/main's pack, so the exe still runs them all (PACK_VERSIONS="1.8.9 1.21.11 26.2")
#  - ONE persistent cargo target dir, so Rust builds are incremental (kept after the run). It is reused
#    by every branch, and --locked keeps Cargo.lock honest.
#  - The whole build (build.py through the exe copy) holds one flock, so two never share the target dir
#    or the pbuild-gradle dir at once.
#  - Gradle runs with a private GRADLE_USER_HOME (pbuild-gradle, removed at exit) and only that daemon
#    is stopped; other sessions' daemons are never touched.
set -euo pipefail
B=$1; N=$2
PACK_VERSIONS=${PACK_VERSIONS:-1.8.9 26.2}
for v in $PACK_VERSIONS; do
  [[ $v =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || { echo "bad PACK_VERSIONS name: $v" >&2; exit 2; }
done
REPO=${REPO:-/home/claude/repos/arctic-launcher}
WORK=/home/claude/work-tmp
mkdir -p "$WORK" /home/claude/out
exec 9>"$WORK/pbuild.lock"
flock 9   # held until this script exits, covering the exe copy too

W=$(mktemp -d -p "$WORK" "pbuild-$N-XXXX")
export CARGO_TARGET_DIR=$WORK/pbuild-target
export GRADLE_USER_HOME=$WORK/pbuild-gradle
mkdir -p "$CARGO_TARGET_DIR" "$GRADLE_USER_HOME"
cleanup() {
  # Stops only daemons of our private GRADLE_USER_HOME (no global --stop).
  (cd "$W/mod" 2>/dev/null && ./gradlew --stop >/dev/null 2>&1) || true
  git -C "$REPO" worktree remove --force "$W" 2>/dev/null || rm -rf "$W"
  rm -rf "$GRADLE_USER_HOME"
}
trap cleanup EXIT

git -C "$REPO" fetch -q origin "$B" main
git -C "$REPO" worktree add -q --detach "$W" "origin/$B"
cd "$W"
sed -i 's/const PERSONAL_BUILD: bool = false/const PERSONAL_BUILD: bool = true/' crates/arctic-core/src/update/mod.rs
grep -q "const PERSONAL_BUILD: bool = true" crates/arctic-core/src/update/mod.rs   # fail if the sed missed
git show origin/main:mod/dist/arctic-client.pack > "$W/base.pack"
python3 mod/build.py --jobs 2 --versions "$PACK_VERSIONS" --base-pack "$W/base.pack"

cargo xwin build --release --locked --target x86_64-pc-windows-msvc -p arctic-app
cp "$CARGO_TARGET_DIR/x86_64-pc-windows-msvc/release/arctic-launcher.exe" "/home/claude/out/$N-personal.exe"
echo "built /home/claude/out/$N-personal.exe"
