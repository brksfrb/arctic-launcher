#!/usr/bin/env bash
set -euo pipefail

tag=${1:?release tag required}
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

gh release view "$tag" --json assets --jq '.assets[].name' > "$work/assets"
printf 'Release assets for %s:\n' "$tag"
cat "$work/assets"
gh release download "$tag" --pattern SHA256SUMS.txt --pattern SHA256SUMS-unsigned.txt --dir "$work"

status=0
for sums in SHA256SUMS.txt SHA256SUMS-unsigned.txt; do
  if [[ ! -s "$work/$sums" ]]; then
    printf '::error::%s is missing or empty\n' "$sums" >&2
    status=1
    continue
  fi
  awk -v sums="$sums" '
    NR == FNR {
      if (length($1) == 64 && $1 ~ /^[[:xdigit:]]+$/ && substr($0, 65, 2) ~ /^ [ *]$/)
        covered[substr($0, 67)] = 1
      next
    }
    $0 != "SHA256SUMS.txt" && $0 != "SHA256SUMS-unsigned.txt" && !($0 in covered) {
      printf "::error::%s is missing from %s\n", $0, sums
      missing = 1
    }
    END { exit missing }
  ' "$work/$sums" "$work/assets" || status=1
done
exit "$status"
