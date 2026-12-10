# Shared helpers for the Android runtime builds. Source it; don't run it.
# Every download is pinned and checked before use (docs/android-plan.md lists them).
set -euo pipefail

: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
NDK_VERSION=29.0.14206865
NDK="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"
API=29
TRIPLE=aarch64-linux-android
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TC/bin/$TRIPLE$API-clang"
CXX="$TC/bin/$TRIPLE$API-clang++"
AR="$TC/bin/llvm-ar"
STRIP="$TC/bin/llvm-strip"
JOBS="${JOBS:-8}"
[ -x "$CC" ] || { echo "NDK r29 not found at $NDK" >&2; exit 1; }

# fetch <url> <sha256> <dest-file>
fetch() {
    local url=$1 sum=$2 dest=$3
    if [ ! -f "$dest" ]; then
        curl -sfL --retry 3 -o "$dest.part" "$url"
        mv "$dest.part" "$dest"
    fi
    echo "$sum  $dest" | sha256sum -c --quiet - || { echo "checksum mismatch: $dest" >&2; exit 1; }
}

# git_at <url> <tag> <commit> <dest-dir>: a shallow clone, checked against the pinned commit.
git_at() {
    local url=$1 tag=$2 commit=$3 dest=$4
    [ -d "$dest/.git" ] || git clone -q --depth 1 --branch "$tag" "$url" "$dest"
    local head
    head=$(git -C "$dest" rev-parse HEAD)
    [ "$head" = "$commit" ] || { echo "$dest is at $head, expected $commit" >&2; exit 1; }
}
