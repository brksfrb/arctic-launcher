#!/usr/bin/env bash
# shaderc and SPIRV-Cross for Android arm64, for Minecraft 26.3 and newer: its renderer compiles
# every shader to SPIR-V with shaderc and, for OpenGL, turns that back into GLSL with
# SPIRV-Cross (LWJGL's lwjgl-shaderc and lwjgl-spvc bind libshaderc.so and libspirv-cross.so;
# the game stops at "Failed to locate library: libshaderc.so" without them). Upstream sources
# at the commits LWJGL 3.4.3's own natives name (their libshaderc.so.git and
# libspirv-cross.so.git), glslang, SPIRV-Tools and SPIRV-Headers at the commits that shaderc
# release pins in its DEPS file. The C++ runtime is linked in, so the two libraries need
# nothing but the system's libc and libm.
#   build-shaderc.sh <work-dir> <out-dir>   (the folder of the LWJGL 3.4.3 natives)
source "$(dirname "$0")/common.sh"
WORK=$(realpath -m "$1"); OUT=$(realpath -m "$2"); mkdir -p "$WORK" "$OUT"
cd "$WORK"

# src <github-repo> <commit> <sha256 of the commit's tarball>: unpacked into ./<name>
src() {
    local repo=$1 commit=$2 sum=$3 name
    name=$(basename "$repo")
    fetch "https://github.com/$repo/archive/$commit.tar.gz" "$sum" "$name-$commit.tar.gz"
    if [ ! -d "$name" ]; then
        tar xzf "$name-$commit.tar.gz"
        mv "$name-$commit" "$name"
    fi
}
# shaderc v2026.3
src google/shaderc 2c8cae778eec0283b44acbe7ed1a386865d78799 e6d6492a363cdef271e466f67cae3ad0d48f7e748491b8e2fe51424c08e391ad
src KhronosGroup/glslang 168d452a4f460d24b588fed08477a81c44ee27a1 c167b2474af06cbab93abae8249efaf88fb79a09f30488e2a24d399e4258ce7a
src KhronosGroup/SPIRV-Tools b707790a898e44038547df54580022fc1cf89c3d 05d8af89737bde57571c48dbd36714c9f520a69623e14de72c3be6b600e277d6
src KhronosGroup/SPIRV-Headers 29981f65241605e08b0ede4cfeb999fe3b723c6a 232899f1ad4104fb5bc377b94596c7621575eee62ad9a9e8f929b63a7dd8a7ad
src KhronosGroup/SPIRV-Cross 6c09849fe88c48eaed08413aa022aaa136a3a057 b81b9956289950570953738e666a031ca32ff64e4fc925eba89f227c42109518

ANDROID=(-G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API -DANDROID_STL=c++_static
    -DCMAKE_BUILD_TYPE=Release)

if [ ! -f shaderc-build/build.ninja ]; then
    cmake -S shaderc -B shaderc-build "${ANDROID[@]}" \
        -DSHADERC_GLSLANG_DIR="$WORK/glslang" -DSHADERC_SPIRV_TOOLS_DIR="$WORK/SPIRV-Tools" \
        -DSHADERC_SPIRV_HEADERS_DIR="$WORK/SPIRV-Headers" \
        -DSHADERC_SKIP_TESTS=ON -DSHADERC_SKIP_EXAMPLES=ON -DSHADERC_SKIP_COPYRIGHT_CHECK=ON \
        -DSPIRV_SKIP_EXECUTABLES=ON -DSPIRV_SKIP_TESTS=ON \
        -DENABLE_GLSLANG_BINARIES=OFF -DGLSLANG_TESTS=OFF \
        > shaderc-cmake.log 2>&1 || { tail -30 shaderc-cmake.log; exit 1; }
fi
ninja -C shaderc-build -j "$JOBS" shaderc_shared > shaderc-ninja.log 2>&1 || { grep -E "error|FAILED" shaderc-ninja.log | head -30; exit 1; }

if [ ! -f spirv-cross-build/build.ninja ]; then
    cmake -S SPIRV-Cross -B spirv-cross-build "${ANDROID[@]}" \
        -DSPIRV_CROSS_SHARED=ON -DSPIRV_CROSS_STATIC=ON -DSPIRV_CROSS_CLI=OFF \
        -DSPIRV_CROSS_ENABLE_TESTS=OFF \
        > spirv-cross-cmake.log 2>&1 || { tail -30 spirv-cross-cmake.log; exit 1; }
fi
ninja -C spirv-cross-build -j "$JOBS" spirv-cross-c-shared > spirv-cross-ninja.log 2>&1 || { grep -E "error|FAILED" spirv-cross-ninja.log | head -30; exit 1; }

# Under the names LWJGL looks for in org.lwjgl.librarypath.
cp "$(find shaderc-build -name 'libshaderc_shared.so' | head -1)" "$OUT/libshaderc.so"
cp "$(find spirv-cross-build -name 'libspirv-cross-c-shared.so*' -type f | head -1)" "$OUT/libspirv-cross.so"
"$STRIP" --strip-unneeded "$OUT/libshaderc.so" "$OUT/libspirv-cross.so"
mkdir -p "$OUT/legal"
cp shaderc/LICENSE "$OUT/legal/shaderc-LICENSE"
cp glslang/LICENSE.txt "$OUT/legal/glslang-LICENSE.txt"
cp SPIRV-Tools/LICENSE "$OUT/legal/SPIRV-Tools-LICENSE"
cp SPIRV-Headers/LICENSE "$OUT/legal/SPIRV-Headers-LICENSE"
cp SPIRV-Cross/LICENSE "$OUT/legal/SPIRV-Cross-LICENSE"
ls -la "$OUT"
