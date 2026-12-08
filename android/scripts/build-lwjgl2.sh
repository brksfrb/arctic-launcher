#!/usr/bin/env bash
# Our LWJGL 2 layer for Minecraft 1.12.2 and older (android/lwjgl2): LWJGL 2 has no Android
# port, so its Linux backend classes are replaced by ours over our GLFW, and its natives are
# ours. LWJGL 2's jar itself still comes from Mojang (or Legacy Fabric) at runtime.
#   natives/lwjgl-2/arctic-lwjgl2.jar  LinuxDisplay, LinuxContextImplementation,
#                                      LinuxSysImplementation: ahead of LWJGL's jar on the classpath
#   natives/lwjgl-2/liblwjgl.so        their natives and those of LWJGL 2's OpenGL/OpenAL classes
#   natives/lwjgl-2/libopenal.so       our OpenAL, where LWJGL 2's AL.create looks for it
# Needs a host JDK (javac, jar) and the output of build-arctic-natives.sh (for libopenal.so;
# liblwjgl.so finds our libglfw.so one folder up at runtime).
#   build-lwjgl2.sh <work-dir> <arctic-natives-out> <out-dir>
source "$(dirname "$0")/common.sh"
SRC=$(realpath "$(dirname "$0")/../lwjgl2")
WORK=$(realpath -m "$1"); OURS=$(realpath "$2"); OUT=$(realpath -m "$3"); mkdir -p "$WORK" "$OUT"

# LWJGL 2.9.4 as Minecraft 1.8.9-1.12.2 use it, from Mojang's library server: to compile our
# classes against and to read the native methods from. Its SHA-1 in Mojang's version files is
# 697517568c68e78ae0b4544145af031c81082dfe.
LWJGL2_URL=https://libraries.minecraft.net/org/lwjgl/lwjgl/lwjgl/2.9.4-nightly-20150209/lwjgl-2.9.4-nightly-20150209.jar
LWJGL2_SHA=833e721817f70d1445eec13d8ce5a86e12af70efac5014356302e2bbc68b3fe2
fetch "$LWJGL2_URL" "$LWJGL2_SHA" "$WORK/lwjgl-2.9.4.jar"

rm -rf "$WORK/classes" && mkdir -p "$WORK/classes"
# Java 8 bytecode: these load next to LWJGL 2 on any Java the game runs with.
javac -nowarn --release 8 -Xlint:-options -cp "$WORK/lwjgl-2.9.4.jar" -d "$WORK/classes" \
    $(find "$SRC/java" -name '*.java' | sort)
rm -f "$OUT/arctic-lwjgl2.jar"
(cd "$WORK/classes" && jar --create --file "$OUT/arctic-lwjgl2.jar" --date=2020-01-01T00:00:00Z .)

java "$SRC/gen/GenStubs.java" "$WORK/lwjgl-2.9.4.jar" "$WORK/stubs.c"
"$CC" -O2 -fPIC -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Werror -shared \
    -Wl,-z,max-page-size=16384 -Wl,--no-undefined -Wl,-soname,liblwjgl.so \
    -o "$OUT/liblwjgl.so" "$SRC/native/arctic_lwjgl2.c" "$WORK/stubs.c" -llog -ldl
"$STRIP" --strip-unneeded "$OUT/liblwjgl.so"
cp "$OURS/libopenal.so" "$OUT/libopenal.so"
ls -la "$OUT"
