#!/usr/bin/env bash
# Regenerate THIRD_PARTY_NOTICES: the hand-written head, then the cargo-about crate list.
# Needs cargo-about (cargo install cargo-about --locked --features cli).
# Set CARGO_TARGET_DIR if you want the build output kept out of ./target.
#   scripts/generate-third-party-notices.sh
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(dirname "$here")
cd "$root"
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
cargo about generate --locked --workspace -c "$here/about.toml" "$here/about.hbs" -o "$tmp"
{
  cat "$here/third-party-notices.head.md"
  cat "$tmp"
} > "$root/THIRD_PARTY_NOTICES"
echo "Wrote $root/THIRD_PARTY_NOTICES"
