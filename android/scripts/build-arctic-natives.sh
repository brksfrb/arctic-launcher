#!/usr/bin/env bash
# Our own native code: libglfw.so (GLFW API on Android), libopenal.so (OpenAL 1.1 on AAudio), libarctic_runtime.so (starts the JVM,
# JNI for GameActivity) and the arctic_run_test harness.
#   build-arctic-natives.sh <out-dir>
source "$(dirname "$0")/common.sh"
SRC=$(realpath "$(dirname "$0")/../native"); OUT=$(realpath -m "$1"); mkdir -p "$OUT"
FLAGS=(-O2 -fPIC -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Werror)
LINK=(-Wl,-z,max-page-size=16384 -Wl,--no-undefined)
"$CC" "${FLAGS[@]}" -shared "${LINK[@]}" -o "$OUT/libglfw.so" "$SRC/glfw/arctic_glfw.c" -landroid -lnativewindow -llog -ldl -lm
"$CC" "${FLAGS[@]}" -shared "${LINK[@]}" -o "$OUT/libopenal.so" "$SRC/openal/arctic_openal.c" -laaudio -llog -lm
"$CC" "${FLAGS[@]}" -shared "${LINK[@]}" -o "$OUT/libarctic_runtime.so" \
    "$SRC/runtime/arctic_runtime.c" "$SRC/runtime/arctic_vk_probe.c" "$SRC/runtime/arctic_runtime_jni.c" \
    -landroid -llog -ldl
"$CC" "${FLAGS[@]}" -fPIE -pie -o "$OUT/arctic_run_test" \
    "$SRC/runtime/arctic_run_test.c" "$SRC/runtime/arctic_runtime.c" "$SRC/runtime/arctic_vk_probe.c" -llog -ldl
"$STRIP" --strip-unneeded "$OUT/libglfw.so" "$OUT/libopenal.so" "$OUT/libarctic_runtime.so" "$OUT/arctic_run_test"
ls -la "$OUT"
