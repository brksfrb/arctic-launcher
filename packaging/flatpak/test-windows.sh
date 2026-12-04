#!/usr/bin/env bash
set -euo pipefail
results=${1:?test results directory}
app=com.arcticlauncher.ArcticLauncher
capture_results() {
  flatpak kill "$app" 2>/dev/null || true
  if [ -n "${title_game_dir:-}" ] && [ -d "$title_game_dir/screenshots" ]; then
    cp -a "$title_game_dir/screenshots" "$results/title-screenshots"
  fi
  if [ -n "${title_game_dir:-}" ] && [ -d "$title_game_dir/replay_videos" ]; then
    cp -a "$title_game_dir/replay_videos" "$results/replay-videos"
  fi
}
trap capture_results EXIT
pulseaudio --start --exit-idle-time=-1
pactl load-module module-null-sink sink_name=ci
flatpak run --command=xrandr "$app" --query > "$results/display-modes.txt"

# A JVM stalled on its render thread cannot run the in-game timeout callback.
# Preserve its thread dump before the outer timeout kills this disposable CI game.
run_replay() {
  local instance=$1 log=$2 game_pid diagnostic_pid result=0
  timeout 420 flatpak run --command=arctic "$app" --json launch --instance "$instance" --offline FlatpakTest --memory 2G --wait > "$log" 2>&1 &
  game_pid=$!
  (sleep 200; if kill -0 "$game_pid" 2>/dev/null; then pkill -QUIT -x java || true; fi) &
  diagnostic_pid=$!
  wait "$game_pid" || result=$?
  kill "$diagnostic_pid" 2>/dev/null || true
  wait "$diagnostic_pid" 2>/dev/null || true
  return "$result"
}

flatpak run "$app" --no-intro > "$results/launcher.log" 2>&1 &
pid=$!
ready=false
for ((i=0; i<45; i++)); do
  kill -0 "$pid"
  if xwininfo -root -tree | grep -q 'Arctic Launcher'; then ready=true; break; fi
  sleep 1
done
test "$ready" = true
sleep 5
kill -0 "$pid"
import -window root "$results/launcher.png"
flatpak kill "$app"
wait "$pid" || true

# The self-test logs a "packstest:" line about 10 s after the mod starts. If none shows up within
# 120 s of launch the game is not running the test at all (for example the Arctic Client was built
# without development scenes): fail with that reason instead of waiting for the outer timeout.
flatpak run --command=arctic "$app" --json launch --instance flatpak-packs --offline FlatpakTest --memory 2G --wait > "$results/packs.log" 2>&1 &
packs_pid=$!
packs_result=
for ((i=0; i<240; i++)); do
  if grep -qF 'packstest: passed' "$results/packs.log"; then packs_result=passed; break; fi
  if grep -qF 'packstest: FAILED' "$results/packs.log"; then packs_result=failed; break; fi
  if ! kill -0 "$packs_pid" 2>/dev/null; then packs_result=exited; break; fi
  if [ "$i" -ge 120 ] && ! grep -qF 'packstest:' "$results/packs.log"; then packs_result=never-started; break; fi
  sleep 1
done
case "$packs_result" in
  never-started) echo 'packstest: FAILED the self-test did not start 120 s after launch (is the client built with development scenes?)' | tee -a "$results/packs.log" ;;
  exited) sleep 1; grep -qF 'packstest: passed' "$results/packs.log" || echo 'packstest: FAILED the game exited without a result' | tee -a "$results/packs.log" ;;
  '') echo 'packstest: FAILED no result within 240 s' | tee -a "$results/packs.log" ;;
esac
flatpak kill "$app" 2>/dev/null || true
wait "$packs_pid" 2>/dev/null || true
if grep -F 'packstest: FAILED' "$results/packs.log"; then exit 1; fi
grep -F 'packstest: passed' "$results/packs.log"
packs_game_dir=${2:?packs game directory}
if [ -d "$packs_game_dir/screenshots" ]; then cp -a "$packs_game_dir/screenshots" "$results/packs-screenshots"; fi

title_game_dir=${3:?title compatibility game directory}
modmenu_file=$(find "$title_game_dir/mods" -maxdepth 1 -type f -iname 'modmenu-*.jar' -printf '%f\n')
flashback_file=$(find "$title_game_dir/mods" -maxdepth 1 -type f -iname 'flashback*.jar' -printf '%f\n')
test -n "$modmenu_file" && test -n "$flashback_file"
title_failed=false
for variant in plain modmenu flashback both; do
  expected=""
  menu=off
  replay=off
  case "$variant" in
    modmenu) menu=on; expected=modmenu ;;
    flashback) replay=on; expected=flashback ;;
    both) menu=on; replay=on; expected=modmenu,flashback ;;
  esac
  flatpak run --command=arctic "$app" mods toggle "$modmenu_file" --instance flatpak-title "$menu"
  flatpak run --command=arctic "$app" mods toggle "$flashback_file" --instance flatpak-title "$replay"
  flatpak run --command=arctic "$app" instances edit flatpak-title \
    --jvm-args="-Darctic.selftest=title-compat -Darctic.selftest.titleMods=$expected"
  if ! timeout 240 flatpak run --command=arctic "$app" --json launch --instance flatpak-title --offline FlatpakTest --memory 2G --wait > "$results/title-$variant.log" 2>&1; then
    title_failed=true
    flatpak kill "$app" 2>/dev/null || true
  fi
  if ! grep -F 'titlecompat: passed' "$results/title-$variant.log" || grep -F 'titlecompat: FAILED' "$results/title-$variant.log"; then
    title_failed=true
  fi
  if [ -d "$title_game_dir/screenshots" ]; then cp -a "$title_game_dir/screenshots" "$results/title-$variant-screenshots"; fi
done

# Record, save and play back a real world with and without Flashback. Run both
# cases even if one fails so a compatibility regression is distinguishable.
replay_failed=false
flatpak run --command=arctic "$app" mods toggle "$modmenu_file" --instance flatpak-title off
flatpak run --command=arctic "$app" instances edit flatpak-title --jvm-args="-Darctic.selftest=replay -Darctic.ffmpeg=${ARCTIC_TEST_FFMPEG:?test ffmpeg path}"
for variant in plain flashback; do
  enabled=off
  if [ "$variant" = flashback ]; then enabled=on; fi
  flatpak run --command=arctic "$app" mods toggle "$flashback_file" --instance flatpak-title "$enabled"
  if ! run_replay flatpak-title "$results/replay-$variant.log"; then
    replay_failed=true
    flatpak kill "$app" 2>/dev/null || true
  fi
  if ! grep -F 'replaytest: PASSED' "$results/replay-$variant.log" || grep -E '(replaytest|worldtest): FAILED' "$results/replay-$variant.log"; then
    replay_failed=true
  fi
done
if ! run_replay flatpak-legacy "$results/replay-legacy.log"; then
  replay_failed=true
  flatpak kill "$app" 2>/dev/null || true
fi
if ! grep -F 'replaytest: PASSED' "$results/replay-legacy.log" || grep -E '(replaytest|worldtest): FAILED' "$results/replay-legacy.log"; then
  replay_failed=true
fi
test "$title_failed" = false && test "$replay_failed" = false

flatpak run --command=arctic "$app" --json launch --instance flatpak-test --offline FlatpakTest --memory 2G --wait > "$results/game.log" 2>&1 &
pid=$!
ready=false
for ((i=0; i<240; i++)); do
  kill -0 "$pid"
  if grep -q '"event":"window_ready"' "$results/game.log"; then ready=true; break; fi
  sleep 1
done
test "$ready" = true
sleep 20
kill -0 "$pid"
xwininfo -root -tree > "$results/game-windows.txt"
grep -Ei 'minecraft|arctic' "$results/game-windows.txt"
if grep -E 'Error starting SoundSystem|Error while loading the narrator' "$results/game.log"; then exit 1; fi
import -window root "$results/game.png"
flatpak kill "$app"
wait "$pid" || true
