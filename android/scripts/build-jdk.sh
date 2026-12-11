#!/usr/bin/env bash
# OpenJDK for Android arm64 (bionic), HotSpot server VM, from the official openjdk/mobile
# repository plus our patches in android/jdk/patches. Output: <work>/jdk-mobile/build/
# android-aarch64/images/jdk, which package-runtime.sh trims into the APK's runtime.
#
# Needs: Temurin 26 (boot JDK), a host C compiler, GNU m4 + autoconf (both from ftp.gnu.org,
# GPG-checked). CUPS and fontconfig are needed as headers only (headless AWT's code is
# compiled against them; nothing on Android loads those libraries). Patch 0007 builds the
# headless AWT and Java 2D libraries, which Minecraft 1.12.2 and older need for their textures.
#   build-jdk.sh <work-dir>
source "$(dirname "$0")/common.sh"
HERE=$(realpath "$(dirname "$0")")
WORK=$(realpath -m "$1"); mkdir -p "$WORK"; cd "$WORK"

JDK_COMMIT=c13417aa36f8f44755d0984b58aa735d0b41f233
BOOT_URL="https://github.com/adoptium/temurin26-binaries/releases/download/jdk-26.0.2.1%2B1/OpenJDK26U-jdk_x64_linux_hotspot_26.0.2.1_1.tar.gz"
BOOT_SHA=451c12e68747bcfa2fb5a2c16b00483fedb9fa6d77bc962d30957f76ac17044d
M4_SHA=63aede5c6d33b6d9b13511cd0be2cac046f2e70fd0a07aa9573a04a82783af96
AUTOCONF_SHA=afb181a76e1ee72832f6581c0eddf8df032b83e2e0239ef79ebedc4467d92d6e
CUPS_SHA=660288020dd6f79caf799811c4c1a3207a48689899ac2093959d70a3bdcb7699
FONTCONFIG_SHA=63a0658d0e06e0fa886106452b58ef04f21f58202ea02a94c39de0d3335d7c0e

# Build tools
fetch "$BOOT_URL" "$BOOT_SHA" boot-jdk.tar.gz
[ -d bootjdk ] || { mkdir bootjdk && tar xzf boot-jdk.tar.gz -C bootjdk --strip-components=1; }
fetch https://ftp.gnu.org/gnu/m4/m4-1.4.19.tar.xz "$M4_SHA" m4-1.4.19.tar.xz
fetch https://ftp.gnu.org/gnu/autoconf/autoconf-2.72.tar.gz "$AUTOCONF_SHA" autoconf-2.72.tar.gz
export PATH="$WORK/tools/bin:$PATH"
if [ ! -x tools/bin/autoconf ]; then
    tar xJf m4-1.4.19.tar.xz && (cd m4-1.4.19 && ./configure -q --prefix="$WORK/tools" && make -s -j"$JOBS" && make -s install)
    tar xzf autoconf-2.72.tar.gz && (cd autoconf-2.72 && ./configure -q --prefix="$WORK/tools" && make -s && make -s install)
fi
fetch https://github.com/OpenPrinting/cups/releases/download/v2.4.14/cups-2.4.14-source.tar.gz "$CUPS_SHA" cups.tar.gz
fetch https://www.freedesktop.org/software/fontconfig/release/fontconfig-2.15.0.tar.xz "$FONTCONFIG_SHA" fontconfig.tar.xz
if [ ! -d hdr ]; then
    mkdir -p hdr/cups hdr/fontconfig
    tar xzf cups.tar.gz --wildcards 'cups-2.4.14/cups/*.h' && cp cups-2.4.14/cups/*.h hdr/cups/
    tar xJf fontconfig.tar.xz --wildcards 'fontconfig-2.15.0/fontconfig/*.h' && cp fontconfig-2.15.0/fontconfig/*.h hdr/fontconfig/
fi

# Source at the pinned commit, with our patches
if [ ! -d jdk-mobile ]; then
    git init -q jdk-mobile
    git -C jdk-mobile fetch -q --depth 1 https://github.com/openjdk/mobile.git "$JDK_COMMIT"
    git -C jdk-mobile checkout -q FETCH_HEAD
    for p in "$HERE"/../jdk/patches/*.patch; do git -C jdk-mobile apply "$p"; done
fi
[ "$(git -C jdk-mobile rev-parse HEAD)" = "$JDK_COMMIT" ] || { echo "jdk-mobile is not at $JDK_COMMIT" >&2; exit 1; }
cd jdk-mobile
COMMON=(--disable-warnings-as-errors --with-boot-jdk="$WORK/bootjdk" --with-debug-level=release
        --with-native-debug-symbols=none --with-vendor-name=Arctic --with-cups-include="$WORK/hdr")

# A host JDK of the same version and vendor: cross builds run its jlink on the Android modules.
[ -d build/linux-x64-build ] || bash ./configure "${COMMON[@]}" --with-conf-name=linux-x64-build --enable-headless-only
make CONF=linux-x64-build JOBS="$JOBS" jdk-image

[ -d build/android-aarch64 ] || bash ./configure "${COMMON[@]}" --with-conf-name=android-aarch64 \
    --openjdk-target=$TRIPLE --with-toolchain-type=clang \
    --with-toolchain-path="$TC/bin" --with-sysroot="$TC/sysroot" \
    --with-build-jdk="$PWD/build/linux-x64-build/images/jdk" \
    --with-fontconfig-include="$WORK/hdr" --with-freetype=bundled --enable-headless-only \
    --with-extra-ldflags="-target $TRIPLE$API"
make CONF=android-aarch64 JOBS="$JOBS" images
echo "JDK image: $PWD/build/android-aarch64/images/jdk"
