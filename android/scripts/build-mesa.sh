#!/usr/bin/env bash
# Mesa for Android arm64, built from the signed mesa3d.org release with the NDK:
#  - zink: desktop OpenGL (compat + core) on the phone's own Vulkan driver (the real renderer)
#  - softpipe: a CPU fallback, used by the test harness (qemu has no GPU)
# Output: libEGL_mesa.so, libGLESv2_mesa.so and libgallium_dri.so in <out-dir>. The _mesa
# suffix keeps them apart from the system's own libEGL.so/libGLESv2.so in the app process.
# Needs meson >= 1.4, mako, bison and flex on PATH (pinned, see docs/android-plan.md).
#   build-mesa.sh <work-dir> <out-dir>
source "$(dirname "$0")/common.sh"
HERE=$(realpath "$(dirname "$0")")
WORK=$(realpath -m "$1"); OUT=$(realpath -m "$2"); mkdir -p "$WORK" "$OUT"

MESA_VER=26.3.1
MESA_SHA=4e4e438eac7b840a9383988cbb7c08dad8041da544b9319fc26d319fa7348961

cd "$WORK"
fetch "https://archive.mesa3d.org/mesa-$MESA_VER.tar.xz" "$MESA_SHA" "mesa-$MESA_VER.tar.xz"
if [ ! -d "mesa-$MESA_VER" ]; then
    tar xJf "mesa-$MESA_VER.tar.xz"
    for p in "$HERE"/../mesa/patches/*.patch; do
        patch -s -d "mesa-$MESA_VER" -p1 < "$p"
    done
fi

cat > cross.ini <<CROSS
[binaries]
c = ['$CC']
cpp = ['$CXX']
ar = '$AR'
strip = '$STRIP'
pkg-config = '/bin/false'

[host_machine]
# 'linux', not 'android': Mesa's Android platform needs gralloc/libhardware, which apps
# can't load. We use EGL's surfaceless platform and present frames ourselves (our GLFW).
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
CROSS

if [ ! -f build/build.ninja ]; then
    meson setup build "mesa-$MESA_VER" --cross-file cross.ini --buildtype=release \
        --prefix=/ -Db_ndebug=true \
        -Dplatforms= -Degl-lib-suffix=_mesa -Dgles-lib-suffix=_mesa -Dlibdrm:default_library=static \
        -Dgallium-drivers=zink,softpipe -Dvulkan-drivers= -Dllvm=disabled \
        -Degl=enabled -Dopengl=true -Dgles1=disabled -Dgles2=enabled -Dglx=disabled \
        -Dgbm=disabled -Dxmlconfig=disabled -Dzstd=disabled -Dexpat=disabled \
        -Dvalgrind=disabled -Dlibunwind=disabled -Dlmsensors=disabled \
        -Dbuild-tests=false -Dshader-cache=enabled -Dallow-fallback-for=libdrm \
        -Dc_args=-I$WORK/mesa-$MESA_VER/include/android_stub \
        -Dcpp_args=-I$WORK/mesa-$MESA_VER/include/android_stub \
        -Dc_link_args="['-Wl,-z,max-page-size=16384','-llog','-lsync']" \
        -Dcpp_link_args="['-Wl,-z,max-page-size=16384','-llog','-lsync']" \
        > meson-setup.log 2>&1 || { tail -40 meson-setup.log; exit 1; }
fi
ninja -C build -j "$JOBS" > ninja.log 2>&1 || { grep -E "error:|^FAILED" ninja.log | cut -c1-300 | head -30; exit 1; }
rm -rf stage && DESTDIR="$WORK/stage" ninja -C build install > install.log 2>&1
find stage -name '*.so*' -type f | while read -r f; do
    n=$(basename "$f"); n=${n%%.so*}.so
    cp "$f" "$OUT/$n"; "$STRIP" --strip-unneeded "$OUT/$n"
done
mkdir -p "$OUT/legal" && cp "mesa-$MESA_VER/docs/license.rst" "$OUT/legal/Mesa-license.rst"
ls -la "$OUT"
