#!/bin/bash
# Build the x86_64 AppImage from an already built launcher binary.
#   packaging/appimage/build.sh <arctic-launcher binary> <output .AppImage>
# The tools are pinned by version and SHA-256. Scratch space is $WORK (default: a new directory
# under $TMPDIR); it is removed at the end.
set -euo pipefail

bin=$(readlink -f "${1:?usage: build.sh <arctic-launcher binary> <output.AppImage>}")
out=$(realpath -m "${2:?usage: build.sh <arctic-launcher binary> <output.AppImage>}")
here=$(cd "$(dirname "$0")" && pwd)

APPIMAGETOOL_URL=https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-x86_64.AppImage
APPIMAGETOOL_SHA256=ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0
RUNTIME_URL=https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-x86_64
RUNTIME_SHA256=2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d

# Scratch space: WORK_BASE (CI points it at disk; /tmp can be a RAM tmpfs), else TMPDIR, else /tmp.
base=${WORK_BASE:-${TMPDIR:-/tmp}}
mkdir -p "$base"
work=$(mktemp -d "$base/appimage.XXXXXX")
trap 'rm -rf "$work"' EXIT

fetch() { # url sha256 file
  curl -fsSL --retry 3 -o "$3" "$1"
  echo "$2  $3" | sha256sum -c --quiet -
}
fetch "$APPIMAGETOOL_URL" "$APPIMAGETOOL_SHA256" "$work/appimagetool"
fetch "$RUNTIME_URL" "$RUNTIME_SHA256" "$work/runtime"
chmod +x "$work/appimagetool"

app="$work/AppDir"
mkdir -p "$app/usr/bin"
install -m755 "$bin" "$app/usr/bin/arctic-launcher"
install -m755 "$here/AppRun" "$app/AppRun"
install -m644 "$here/arctic-launcher.desktop" "$app/com.arcticlauncher.ArcticLauncher.desktop"
"$bin" --write-icon "$app/com.arcticlauncher.ArcticLauncher.png" 256
cp "$app/com.arcticlauncher.ArcticLauncher.png" "$app/.DirIcon"

mkdir -p "$(dirname "$out")"
# --appimage-extract-and-run: the runner needs no FUSE to run appimagetool itself.
ARCH=x86_64 "$work/appimagetool" --appimage-extract-and-run --no-appstream \
  --runtime-file "$work/runtime" "$app" "$out"
chmod 755 "$out"
