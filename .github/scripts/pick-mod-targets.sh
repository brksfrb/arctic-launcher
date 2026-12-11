#!/usr/bin/env bash
# Which mod targets does this run build? Prints "all", or the builds space-separated.
#   all: push to main, merge queue, manual run, release, or a pull request that is
#        not a draft and carries the label "ready".
#   else (draft or unlabelled pull request): 1.8.9, 26.2 and the targets of any
#        project folder the PR changed (mod/select_targets.py).
# Needs a full checkout (fetch-depth: 0). Env: EVENT, DRAFT, LABELS (comma separated), BASE_REF.
set -euo pipefail
if [ "$EVENT" = pull_request ] && ! { [ "$DRAFT" = false ] && [[ ",$LABELS," == *,ready,* ]]; }; then
  git diff --name-only "origin/$BASE_REF...HEAD" | python3 mod/select_targets.py
else
  echo all
fi
