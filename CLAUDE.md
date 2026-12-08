# Rules for agents

- Iteration: compile and test only the Minecraft versions your change touches, plus 1.8.9 and 26.2 (`python3 mod/build.py --versions "1.8.9 26.2"`; the rest of the pack is filled from origin/main). Rebuild the full pack (no `--versions`) only as the final commit before merge. CI does the same: full build only for non-draft PRs labelled `ready`, the merge queue and main.
- Never run more than 2 Gradle builds at once, run `./gradlew --stop` when done, and keep build output out of /tmp (use /home/claude/work-tmp).
