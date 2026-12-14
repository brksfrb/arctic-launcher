#!/usr/bin/env bash
set -euo pipefail

missing=()
for tool in "$@"; do
  if ! type -P -- "$tool" >/dev/null; then
    missing+=("$tool")
  fi
done

if ((${#missing[@]})); then
  printf '::error::Missing required tools on PATH: %s\n' "${missing[*]}" >&2
  exit 1
fi
