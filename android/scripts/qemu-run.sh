#!/usr/bin/env bash
# Test harness: starts a prepared game without a phone. qemu-aarch64 (user mode) runs our arm64
# runtime against the bionic libc/linker of an Android system image, with Mesa's softpipe.
# Slow (minutes to the title screen), no network (no Android DNS daemon), no sound device.
#   qemu-run.sh <qemu-aarch64> <android-root> <runtime-stage> <jniLibs-dir> <arctic_run_test> \
#               <launch-file> <log-file> [<frame-dump-dir> [<frame>[,<frame>…]]]
# <android-root>: system/ and apex/ from Google's arm64 system image (docs/android-plan.md).
# The launch file comes from `android_prepare … softpipe` (crates/arctic-android/examples),
# prepared on the host with the same <runtime-stage> paths.
set -euo pipefail
QEMU=$1; ROOT=$(realpath "$2"); STAGE=$(realpath "$3"); JNILIBS=$(realpath "$4"); TEST=$(realpath "$5")
LAUNCH=$(realpath "$6"); LOG=$(realpath -m "$7"); DUMP=${8:-}; FRAMES=${9:-40}
ENV=(-E "LD_LIBRARY_PATH=$STAGE/mesa:$JNILIBS:/apex/com.android.i18n/lib64:/system/lib64"
     -E "ARCTIC_MESA_EGL=$STAGE/mesa/libEGL_mesa.so" -E ARCTIC_AL_SILENT=1 -E "ARCTIC_TEST_LOG=$LOG"
     -E ANDROID_ROOT=/system -E ANDROID_DATA=/data)
if [ -n "$DUMP" ]; then
    mkdir -p "$DUMP"
    # Through qemu's own environment (it hands that to the program): -E splits at commas.
    export ARCTIC_GLFW_DUMP="$(realpath "$DUMP"):$FRAMES"
fi
exec "$QEMU" -L "$ROOT" "${ENV[@]}" "$TEST" "$LAUNCH" "$STAGE/natives/libglfw.so"
