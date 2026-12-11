#!/usr/bin/env bash
# LWJGL natives for Android arm64, compiled from LWJGL's official sources with the NDK.
# The native library must come from the same LWJGL version as the Java jars: 3.4 added JNI
# functions (for example LibFFI.ffi_get_closure_size) that a 3.3.x liblwjgl.so lacks. The Java
# jars still come from Mojang at runtime; only the .so files are ours. The APK carries one set
# per LWJGL version Minecraft uses (natives/lwjgl-<version>/): 1.14-1.18 use 3.2.2, 1.19-1.20.1 use 3.3.1,
# 1.20.2-1.20.4 use 3.3.2, 1.20.5-1.21.x use 3.3.3, 26.1-26.2 use 3.4.1, 26.3 uses 3.4.3.
# Use one work dir per version (libffi is built into it).
#   build-lwjgl-natives.sh <work-dir> <out-dir> [3.2.2|3.3.1|3.3.2|3.3.3|3.4.1|3.4.3]
source "$(dirname "$0")/common.sh"
WORK=$(realpath -m "$1"); OUT=$(realpath -m "$2"); mkdir -p "$WORK" "$OUT"

LWJGL_TAG=${3:-3.4.1}
# The tags are annotated: these are the commits they point at. libffi and FreeType follow the
# versions LWJGL ships with that release (doc/notes/<version>.md).
case "$LWJGL_TAG" in
    3.4.1)
        LWJGL_COMMIT=b800ccffab14396fc529ddb6c931b7c5c5226763
        LIBFFI_VER=3.5.2
        LIBFFI_SHA=f3a3082a23b37c293a4fcd1053147b371f2ff91fa7ea1b2a52e335676bac82dc
        FREETYPE_VER=2.13.2
        FREETYPE_SHA=12991c4e55c506dd7f9b765933e62fd2be2e06d421505d7950a132e4f1bb484d ;;
    3.4.3)
        LWJGL_COMMIT=30fac9b95f99cda97312232be25ba55297bf9951
        LIBFFI_VER=3.8.0
        LIBFFI_SHA=7da3e2d9a171eb0a038f592ecad3ff2bb2550f3496d87b3b29ad0cf4430c0db4
        # Minecraft 26.3 uses Mojang's lwjgl-freetype "3.4.3-mojang-2.15.0": bindings for 2.15.0.
        # freetype-2.15.0.tar.xz.sig: good signature from Werner Lemberg (key BE6C3AAC63AD8E3F).
        FREETYPE_VER=2.15.0
        FREETYPE_SHA=93cd47eb719c325107f2d3cf087d06299e944c3b48a40b55537302304dea1dd5 ;;
    3.3.1|3.3.2|3.3.3)
        case "$LWJGL_TAG" in
            3.3.1) LWJGL_COMMIT=ad602750ad87939276d1889b28a757061e90715b ;;
            3.3.2) LWJGL_COMMIT=4f9767cd5eb87c0e682ec5107b3601bc409d93a9 ;;
            3.3.3) LWJGL_COMMIT=f0ec1437a6149dae00eaa27c47268e5e4efb129f ;;
        esac
        LIBFFI_VER=3.4.8
        LIBFFI_SHA=bc9842a18898bfacb0ed1252c4febcc7e78fa139fd27fdc7a3e30d9d9356119b
        FREETYPE_VER=2.13.2
        FREETYPE_SHA=12991c4e55c506dd7f9b765933e62fd2be2e06d421505d7950a132e4f1bb484d ;;
    3.2.2)
        # Up to 3.2.x LWJGL calls native code through dyncall, not libffi. Its build links
        # prebuilt static libraries; we compile dyncall 1.0 (ISC license, dyncall.org; the
        # headers in LWJGL's tree are that release's) straight into liblwjgl.so.
        LWJGL_COMMIT=330c01908605ac1b87194b36c2902d605a45e182
        DYNCALL_VER=1.0
        # Equal to https://www.dyncall.org/r1.0/SHA256.
        DYNCALL_SHA=d1b6d9753d67dcd4d9ea0708ed4a3018fb5bfc1eca5f37537fba2bc4f90748f2
        LIBFFI_VER= FREETYPE_VER= ;;
    *) echo "no pin for LWJGL $LWJGL_TAG" >&2; exit 1 ;;
esac

cd "$WORK"
git_at https://github.com/LWJGL/lwjgl3.git "$LWJGL_TAG" "$LWJGL_COMMIT" "lwjgl3-$LWJGL_TAG"
CORE_EXTRA=(); CORE_SRC=(); CORE_LINK=()
if [ -n "$LIBFFI_VER" ]; then
    fetch "https://github.com/libffi/libffi/releases/download/v$LIBFFI_VER/libffi-$LIBFFI_VER.tar.gz" "$LIBFFI_SHA" "libffi-$LIBFFI_VER.tar.gz"
    # libffi (static, linked into liblwjgl.so as LWJGL does on desktop).
    if [ ! -f ffi-out/lib/libffi.a ]; then
        rm -rf "libffi-$LIBFFI_VER" && tar xzf "libffi-$LIBFFI_VER.tar.gz"
        # memfd_create is API 30: with API 29 it would be a weak symbol that is null on Android 10.
        (cd "libffi-$LIBFFI_VER" && CC="$CC" AR="$AR" CFLAGS="-O2 -fPIC" ac_cv_func_memfd_create=no ./configure -q \
            --host=$TRIPLE --prefix="$WORK/ffi-out" --disable-shared --enable-static --disable-docs \
            --disable-multi-os-directory && make -s -j"$JOBS" && make -s install) > libffi.log 2>&1 \
            || { tail -30 libffi.log; exit 1; }
    fi
    CORE_LINK=("$WORK/ffi-out/lib/libffi.a")
else
    fetch "https://www.dyncall.org/r$DYNCALL_VER/dyncall-$DYNCALL_VER.tar.gz" "$DYNCALL_SHA" "dyncall-$DYNCALL_VER.tar.gz"
    rm -rf "dyncall-$DYNCALL_VER" && tar xzf "dyncall-$DYNCALL_VER.tar.gz"
    D=dyncall-$DYNCALL_VER
    CORE_SRC=($D/dyncall/dyncall_api.c $D/dyncall/dyncall_callvm.c $D/dyncall/dyncall_callvm_base.c
              $D/dyncall/dyncall_call.S $D/dyncall/dyncall_vector.c $D/dyncall/dyncall_struct.c
              $D/dyncallback/dyncall_thunk.c $D/dyncallback/dyncall_alloc_wx.c
              $D/dyncallback/dyncall_args.c $D/dyncallback/dyncall_callback.c
              $D/dyncallback/dyncall_callback_arch.S $D/dynload/dynload.c $D/dynload/dynload_syms.c)
    # 3.2.2's Linux header includes Xlib for nothing its own code uses, and Callback.c uses
    # stderr without <stdio.h> (glibc's headers pull it in; bionic's don't).
    mkdir -p x11-stub/X11 && : > x11-stub/X11/X.h && : > x11-stub/X11/Xlib.h
    printf '#ifndef __ASSEMBLER__\n#include <stdio.h>\n#endif\n' > x11-stub/pre.h
    CORE_EXTRA=(-I"$D/dyncall" -Ix11-stub -include x11-stub/pre.h)
fi

M=lwjgl3-$LWJGL_TAG/modules/lwjgl
CFLAGS=(-c -std=gnu11 -O3 -fPIC -DNDEBUG -DLWJGL_LINUX -DLWJGL_arm64 -D_GNU_SOURCE
        -D_FILE_OFFSET_BITS=64 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0
        -I"$M/core/src/main/c" -I"$M/core/src/main/c/linux" -Wno-everything)
# --undefined-version: 3.2.2's version script names __wrap_memcpy (a glibc x86 workaround).
LDFLAGS=(-shared -Wl,-z,noexecstack -Wl,--no-undefined -Wl,--undefined-version -Wl,-z,max-page-size=16384
         -Wl,--version-script,lwjgl3-$LWJGL_TAG/config/linux/version.script)

# compile_module <name> <lib-name> <extra cflags...> -- <sources...> -- <link args...>
compile_module() {
    local name=$1 lib=$2; shift 2
    local extra=() srcs=() link=()
    while [ "$1" != "--" ]; do extra+=("$1"); shift; done; shift
    while [ "$1" != "--" ]; do srcs+=("$1"); shift; done; shift
    link=("$@")
    local obj="obj/$name"; rm -rf "$obj"; mkdir -p "$obj"
    printf '%s\n' "${srcs[@]}" | xargs -P "$JOBS" -I{} sh -c \
        '"$0" "$@" -o "'"$obj"'/$(basename {} .c).o" {}' "$CC" "${CFLAGS[@]}" "${extra[@]}"
    "$CC" "${LDFLAGS[@]}" -o "$OUT/$lib" "$obj"/*.o "${link[@]}"
    "$STRIP" --strip-unneeded "$OUT/$lib"
    echo "built $lib"
}

C=$M/core/src
# io_uring bindings are left out: Minecraft doesn't use them, and liburing's compat header
# clashes with bionic's <linux/openat2.h>.
# 3.3.1's UIO binds preadv2/pwritev2 unconditionally, which bionic has from API 33 only.
SKIP_LINUX=liburing
[ "$LWJGL_TAG" = 3.3.1 ] && SKIP_LINUX='liburing|linux_UIO'
compile_module core liblwjgl.so -I"$C/main/c/libffi" -I"$C/main/c/libffi/aarch64" -I"$C/main/c/dyncall" "${CORE_EXTRA[@]}" -- \
    $C/main/c/*.c $C/generated/c/*.c $(ls $C/generated/c/linux/*.c | grep -Ev "$SKIP_LINUX") "${CORE_SRC[@]}" -- \
    "${CORE_LINK[@]}" -ldl
compile_module opengl liblwjgl_opengl.so -I"$M/opengl/src/main/c" -- \
    $(ls $M/opengl/src/generated/c/*.c | grep -v org_lwjgl_opengl_WGL.c) -- -ldl
compile_module stb liblwjgl_stb.so -isystem"$M/stb/src/main/c" -- $M/stb/src/generated/c/*.c -- -lm
compile_module tinyfd liblwjgl_tinyfd.so -I"$M/tinyfd/src/main/c" -- \
    $M/tinyfd/src/main/c/*.c $M/tinyfd/src/generated/c/*.c --

# FreeType: lwjgl-freetype binds libfreetype.so at runtime (no JNI code of its own).
# (LWJGL has FreeType bindings from 3.3.2; Minecraft uses them from 1.20.5.)
if [ -n "$FREETYPE_VER" ] && [ ! -f "$OUT/libfreetype.so" ]; then
    fetch "https://download.savannah.gnu.org/releases/freetype/freetype-$FREETYPE_VER.tar.xz" "$FREETYPE_SHA" "freetype-$FREETYPE_VER.tar.xz"
    rm -rf "freetype-$FREETYPE_VER" ft-build && tar xJf "freetype-$FREETYPE_VER.tar.xz"
    cmake -S "freetype-$FREETYPE_VER" -B ft-build -G Ninja -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API -DBUILD_SHARED_LIBS=ON \
        -DFT_DISABLE_ZLIB=ON -DFT_DISABLE_BZIP2=ON -DFT_DISABLE_PNG=ON \
        -DFT_DISABLE_HARFBUZZ=ON -DFT_DISABLE_BROTLI=ON \
        -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" > freetype.log 2>&1
    cmake --build ft-build -j "$JOBS" >> freetype.log 2>&1 || { tail -30 freetype.log; exit 1; }
    cp -L ft-build/libfreetype.so "$OUT/libfreetype.so"
    "$STRIP" --strip-unneeded "$OUT/libfreetype.so"
    echo "built libfreetype.so"
fi
mkdir -p "$OUT/legal"
cp "lwjgl3-$LWJGL_TAG/LICENSE.md" "$OUT/legal/LWJGL-LICENSE.md"
if [ -n "$LIBFFI_VER" ]; then cp "libffi-$LIBFFI_VER/LICENSE" "$OUT/legal/libffi-LICENSE"; else cp "dyncall-$DYNCALL_VER/LICENSE" "$OUT/legal/dyncall-LICENSE"; fi
if [ -n "$FREETYPE_VER" ]; then cp "freetype-$FREETYPE_VER/docs/FTL.TXT" "$OUT/legal/FreeType-FTL.TXT"; fi
