#!/usr/bin/env bash
# SDL3 for Android arm64, for Minecraft 26.3 and newer (LWJGL's lwjgl-sdl binds libSDL3.so; the
# game no longer uses GLFW). Upstream SDL from the signed libsdl.org release, the version that
# LWJGL release ships, with our video driver (android/sdl/SDL_arcticvideo.c) as SDL's "private"
# driver. Built as Linux-on-bionic like Mesa: SDL's own Android port wants its Java activity,
# the system's GLES-only EGL and a JVM that is Android's, none of which the game process has
# to offer (the game's JVM is HotSpot, its OpenGL is Mesa's). Everything a desktop Linux would
# add (X11, Wayland, audio, joysticks, D-Bus) is off; Minecraft uses SDL for the window, input,
# the clipboard and timing only (sound is OpenAL).
#   build-sdl3.sh <work-dir> <out-dir> [3.4.14]
source "$(dirname "$0")/common.sh"
HERE=$(realpath "$(dirname "$0")")
WORK=$(realpath -m "$1"); OUT=$(realpath -m "$2"); mkdir -p "$WORK" "$OUT"

SDL_VER=${3:-3.4.14}
case "$SDL_VER" in
    # LWJGL 3.4.3's SDL (its libSDL3.so.git names commit 147a8ee3, which is this release's tag).
    # SDL3-3.4.14.tar.gz.sig: good signature from Sam Lantinga (key 30A59377A7763BE6).
    3.4.14) SDL_SHA=30d4aa2b3037718142b32dffd4e72f917ebb6cc5227150e7bb9c45efb2153aeb ;;
    *) echo "no pin for SDL $SDL_VER" >&2; exit 1 ;;
esac

cd "$WORK"
fetch "https://www.libsdl.org/release/SDL3-$SDL_VER.tar.gz" "$SDL_SHA" "SDL3-$SDL_VER.tar.gz"
if [ ! -d "SDL3-$SDL_VER" ]; then
    tar xzf "SDL3-$SDL_VER.tar.gz"
    for p in "$HERE"/../sdl/patches/*.patch; do
        patch -s -d "SDL3-$SDL_VER" -p1 < "$p"
    done
fi
# Every file in src/video/ is part of SDL's build.
cp "$HERE/../sdl/SDL_arcticvideo.c" "SDL3-$SDL_VER/src/video/SDL_arcticvideo.c"

cat > toolchain.cmake <<TOOLCHAIN
# 'Linux', not 'Android': see the top of build-sdl3.sh.
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR aarch64)
set(CMAKE_C_COMPILER "$CC")
set(CMAKE_CXX_COMPILER "$CXX")
set(CMAKE_AR "$AR")
set(CMAKE_STRIP "$STRIP")
set(CMAKE_FIND_ROOT_PATH "$TC/sysroot")
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
TOOLCHAIN

# HAVE_OPENGL: SDL's check wants <GL/gl.h>, which the NDK lacks; SDL's code uses its own
# SDL_opengl.h. Desktop OpenGL is what the game asks SDL's EGL code for.
cmake -S "SDL3-$SDL_VER" -B build -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$WORK/toolchain.cmake" \
    -DCMAKE_C_FLAGS="-DSDL_ARCTIC_LINUX_ON_BIONIC=1 -DSDL_VIDEO_DRIVER_PRIVATE=1" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384 -Wl,--no-undefined -landroid -lnativewindow -llog" \
    -DSDL_SHARED=ON -DSDL_STATIC=OFF -DSDL_TEST_LIBRARY=OFF -DSDL_TESTS=OFF -DSDL_EXAMPLES=OFF \
    -DSDL_INSTALL=OFF -DSDL_UNIX_CONSOLE_BUILD=ON -DSDL_RPATH=OFF \
    -DSDL_OPENGL=ON -DSDL_OPENGLES=ON -DHAVE_OPENGL=1 -DSDL_VULKAN=OFF -DSDL_GPU=OFF -DSDL_RENDER=OFF \
    -DSDL_X11=OFF -DSDL_WAYLAND=OFF -DSDL_KMSDRM=OFF -DSDL_RPI=OFF -DSDL_ROCKCHIP=OFF -DSDL_VIVANTE=OFF \
    -DSDL_OFFSCREEN=OFF -DSDL_DUMMYVIDEO=OFF -DSDL_OPENVR=OFF \
    -DSDL_AUDIO=OFF -DSDL_CAMERA=OFF -DSDL_JOYSTICK=OFF -DSDL_HAPTIC=OFF -DSDL_HIDAPI=OFF \
    -DSDL_SENSOR=OFF -DSDL_POWER=OFF -DSDL_DIALOG=OFF -DSDL_TRAY=OFF \
    -DSDL_DBUS=OFF -DSDL_IBUS=OFF -DSDL_FCITX=OFF -DSDL_LIBUDEV=OFF -DSDL_LIBURING=OFF \
    -DSDL_ASSERTIONS=release > cmake.log 2>&1 || { tail -40 cmake.log; exit 1; }
cmake --build build -j "$JOBS" > build.log 2>&1 || { grep -E "error|FAILED" build.log | cut -c1-300 | head -30; exit 1; }
cp -L build/libSDL3.so "$OUT/libSDL3.so"
"$STRIP" --strip-unneeded "$OUT/libSDL3.so"
mkdir -p "$OUT/legal" && cp "SDL3-$SDL_VER/LICENSE.txt" "$OUT/legal/SDL3-LICENSE.txt"
ls -la "$OUT/libSDL3.so"
