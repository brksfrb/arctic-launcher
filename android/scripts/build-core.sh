#!/usr/bin/env bash
# libarctic_android.so: arctic-core + the JNI layer, for arm64 Android.
# Set ARCTIC_MSA_CLIENT_ID (the public Azure client ID) for Microsoft sign-in, as on desktop.
#   build-core.sh [--offline-accounts]   (prints the library's path)
source "$(dirname "$0")/common.sh"
cd "$(dirname "$0")/../.."
FEATURES=()
[ "${1:-}" = "--offline-accounts" ] && FEATURES=(--features offline-accounts)
export CC_aarch64_linux_android="$CC" AR_aarch64_linux_android="$AR"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
cargo build --release --locked -p arctic-android --target $TRIPLE "${FEATURES[@]}" -j "$JOBS" >&2
echo "${CARGO_TARGET_DIR:-target}/$TRIPLE/release/libarctic_android.so"
