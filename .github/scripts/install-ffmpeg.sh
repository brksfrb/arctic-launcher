#!/usr/bin/env bash
# Make `ffmpeg` available on PATH for the rest of the job.
# 1. Already installed: nothing to do.
# 2. apt works (GitHub-hosted, ryzen): install the distro package.
# 3. Otherwise (Blink: read-only root filesystem): download a pinned static build into a
#    user-writable directory, verify its SHA-256, and add it to GITHUB_PATH.
set -euo pipefail

FFMPEG_VERSION=6.0.1
FFMPEG_URL="https://johnvansickle.com/ffmpeg/old-releases/ffmpeg-${FFMPEG_VERSION}-amd64-static.tar.xz"
FFMPEG_SHA256=28268bf402f1083833ea269331587f60a242848880073be8016501d864bd07a5

if command -v ffmpeg >/dev/null 2>&1 && command -v ffprobe >/dev/null 2>&1; then
  echo "install-ffmpeg: already installed: $(command -v ffmpeg)"
  exit 0
fi

here=$(cd "$(dirname "$0")" && pwd)
if bash "$here/apt-install.sh" --no-recommends ffmpeg; then
  exit 0
fi
echo "install-ffmpeg: apt unavailable; using pinned static build $FFMPEG_VERSION"

[ "$(uname -m)" = x86_64 ] || { echo "install-ffmpeg: no static build for $(uname -m)" >&2; exit 1; }
dest="${RUNNER_TEMP:-${TMPDIR:-$HOME}}/ffmpeg-static"
rm -rf "$dest"; mkdir -p "$dest/bin"
archive="$dest/ffmpeg.tar.xz"
curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 -o "$archive" "$FFMPEG_URL"
echo "$FFMPEG_SHA256  $archive" | sha256sum -c -
tar -xJf "$archive" -C "$dest" --strip-components=1 --wildcards '*/ffmpeg' '*/ffprobe'
mv "$dest/ffmpeg" "$dest/ffprobe" "$dest/bin/"
rm -f "$archive"
"$dest/bin/ffmpeg" -version | head -1
if [ -n "${GITHUB_PATH:-}" ]; then echo "$dest/bin" >> "$GITHUB_PATH"; else echo "export PATH=$dest/bin:\$PATH"; fi
