#!/usr/bin/env bash
set -euo pipefail

tag=${1:?release tag required}
required=(
  arctic-launcher-windows-x64.exe arctic-windows-x64.exe
  arctic-launcher-linux-x64 arctic-linux-x64 arctic-launcher-linux-x64.AppImage
  THIRD_PARTY_NOTICES
)
case ${2:-} in
  --with-macos) required+=(arctic-launcher-macos arctic-launcher-macos.zip arctic-macos) ;;
  '') ;;
  *) printf 'Usage: %s <tag> [--with-macos]\n' "$0" >&2; exit 2 ;;
esac

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

# Resolve the release by ID so this works for drafts as well as published releases.
release=$(gh release view "$tag" --json apiUrl --jq .apiUrl)
gh api "$release" --jq '.assets[] | [.name, .digest] | @tsv' > "$work/assets"
gh release download "$tag" --pattern SHA256SUMS.txt --pattern SHA256SUMS-unsigned.txt --dir "$work"

status=0
for sums in SHA256SUMS.txt SHA256SUMS-unsigned.txt; do
  if [[ ! -s "$work/$sums" ]]; then
    printf '::error::%s is missing or empty\n' "$sums" >&2
    status=1
    continue
  fi
  awk -F "\t" -v sums="$sums" -v required="${required[*]}" '
    function error(message) {
      printf "::error::%s\n", message > "/dev/stderr"
      failed = 1
    }
    function flatpak(name) {
      return name == "arctic-launcher-linux-x64.flatpak" || name == "arctic.flatpakref" || name == "FLATPAK-SHA256SUMS.txt"
    }
    FILENAME == ARGV[1] {
      if ($1 != "SHA256SUMS.txt" && $1 != "SHA256SUMS-unsigned.txt" && !flatpak($1))
        digest[$1] = $2
      next
    }
    {
      sub(/\r$/, "")
      hash = substr($0, 1, 64)
      name = substr($0, 67)
      if (flatpak(name)) next
      if (hash !~ /^[[:xdigit:]]+$/ || substr($0, 65, 2) !~ /^ [ *]$/ || name == "") {
        error("Invalid checksum line in " sums ": " FNR)
        next
      }
      if (name in covered) error("Duplicate entry for " name " in " sums)
      covered[name] = 1
      if (!(name in digest)) error(name " in " sums " is missing from the release")
      # The unsigned Windows hashes refer to the CI artifacts, even after signing.
      else if (!(sums == "SHA256SUMS-unsigned.txt" && name ~ /-windows-x64\.exe$/) &&
               "sha256:" tolower(hash) != tolower(digest[name]))
        error("GitHub asset digest missing or mismatched for " name " in " sums)
    }
    END {
      count = split(required, expected, " ")
      for (i = 1; i <= count; i++)
        if (!(expected[i] in digest)) error("Required asset missing from the release: " expected[i])
      for (name in digest)
        if (!(name in covered)) error(name " is missing from " sums)
      exit failed
    }
  ' "$work/assets" "$work/$sums" || status=1
done
exit "$status"
