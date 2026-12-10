#!/usr/bin/env bash
# Assembles what the APK carries:
#   android/build/runtime-assets/runtime.zip  jdk/ (jlink image), natives/ (our GLFW and OpenAL,
#                                             lwjgl-<version>/ per LWJGL 3 version, lwjgl-2/), mesa/
#                                             (EGL + Gallium), legal/
#   android/build/jniLibs/arm64-v8a/          libarctic_android.so, libarctic_runtime.so,
#                                             libc++_shared.so
#   package-runtime.sh <jdk-image> <lwjgl-out> <mesa-out> <arctic-natives-out> <libarctic_android.so> [<lwjgl2-out>]
# <lwjgl2-out>: build-lwjgl2.sh's output (our LWJGL 2 layer, for Minecraft 1.12.2 and older).
# <lwjgl-out> has one folder per LWJGL version, named after it (3.4.1/, 3.4.3/), each made by
# build-lwjgl-natives.sh.
source "$(dirname "$0")/common.sh"
HERE=$(realpath "$(dirname "$0")")
JDK=$(realpath "$1"); LWJGL=$(realpath "$2"); MESA=$(realpath "$3"); OURS=$(realpath "$4"); CORE=$(realpath "$5")
BUILD="$HERE/../build"
STAGE="$BUILD/runtime-stage"
rm -rf "$STAGE" "$BUILD/runtime-assets" "$BUILD/jniLibs"
mkdir -p "$STAGE/natives" "$STAGE/mesa" "$STAGE/legal" "$BUILD/runtime-assets" "$BUILD/jniLibs/arm64-v8a"

# The JDK, without development tools: what Minecraft, Fabric and mods use (java.se is every
# java.* module), plus the jdk.* modules games and mods reach for.
# jlink from the host build of the same JDK (build-jdk.sh makes both).
JLINK="${JLINK:-$JDK/../../../linux-x64-build/images/jdk/bin/jlink}"
# --strip-java-debug-attributes, not --strip-debug: the natives have no debug info, and the
# host's objcopy can't read arm64 files anyway.
mkdir -p "$BUILD/tmp"
"$JLINK" -J-Djava.io.tmpdir="$BUILD/tmp" --module-path "$JDK/jmods" --output "$STAGE/jdk" \
    --add-modules java.se,jdk.unsupported,jdk.zipfs,jdk.jfr,jdk.management,jdk.net,jdk.charsets,jdk.localedata,jdk.naming.dns,jdk.attach,jdk.httpserver,jdk.crypto.cryptoki,jdk.xml.dom \
    --strip-java-debug-attributes --no-man-pages --no-header-files
# arctic-core is given bin/java as "the player's Java"; it is never run on Android.
find "$STAGE/jdk/bin" -type f ! -name java -delete

cp "$OURS/libglfw.so" "$OURS/libopenal.so" "$STAGE/natives/"
for set in "$LWJGL"/*/; do
    version=$(basename "$set")
    mkdir -p "$STAGE/natives/lwjgl-$version"
    cp "$set"/*.so "$STAGE/natives/lwjgl-$version/"
    for f in "$set"/legal/*; do cp "$f" "$STAGE/legal/lwjgl-$version-$(basename "$f")"; done
done
if [ -n "${6:-}" ]; then
    mkdir -p "$STAGE/natives/lwjgl-2"
    cp "$(realpath "$6")"/* "$STAGE/natives/lwjgl-2/"
fi
cp "$MESA/libEGL_mesa.so" "$MESA/libgallium-"*.so "$STAGE/mesa/"
cp "$MESA"/legal/* "$STAGE/legal/"
for f in "$STAGE"/natives/*.so "$STAGE"/natives/*/*.so "$STAGE"/mesa/*.so; do "$STRIP" --strip-unneeded "$f"; done

(cd "$STAGE" && rm -f ../runtime.zip && zip -q -r -9 -X ../runtime.zip .)
mv "$BUILD/runtime.zip" "$BUILD/runtime-assets/runtime.zip"

cp "$CORE" "$OURS/libarctic_runtime.so" "$BUILD/jniLibs/arm64-v8a/"
cp "$TC/sysroot/usr/lib/$TRIPLE/libc++_shared.so" "$BUILD/jniLibs/arm64-v8a/"
"$STRIP" --strip-unneeded "$BUILD/jniLibs/arm64-v8a/"*.so
du -sh "$STAGE"/* "$BUILD/runtime-assets/runtime.zip" "$BUILD/jniLibs/arm64-v8a"
