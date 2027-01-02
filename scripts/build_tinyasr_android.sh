#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TINYASR_REPO="https://github.com/dkaraush/tinyasr.git"
TINYASR_COMMIT="82df8aaa266baacd80f54f80459028dd24e55b31"
BUILD_TMP="${REPO_ROOT}/app/build/tinyasr-src"
OUT_BASE="${REPO_ROOT}/app/build/generated/tinyasrJniLibs"
JNI_CPP="${REPO_ROOT}/app/src/main/cpp/tinyasr_jni.cpp"
NDK_VERSION="27.1.12297006"

fail() {
    echo "ERROR: $*" >&2
    exit 1
}

command -v git >/dev/null 2>&1 || fail "git is required"
command -v cargo >/dev/null 2>&1 || fail "cargo (Rust toolchain) is required"
command -v rustup >/dev/null 2>&1 || fail "rustup is required"
[[ -f "${JNI_CPP}" ]] || fail "Missing JNI source: ${JNI_CPP}"

# Locate Android NDK
NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "${NDK_DIR}" && -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk/${NDK_VERSION}" ]]; then
    NDK_DIR="${ANDROID_SDK_ROOT}/ndk/${NDK_VERSION}"
fi
if [[ -z "${NDK_DIR}" && -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk/${NDK_VERSION}" ]]; then
    NDK_DIR="${ANDROID_HOME}/ndk/${NDK_VERSION}"
fi
[[ -n "${NDK_DIR}" && -d "${NDK_DIR}" ]] || fail "Android NDK not found. Set ANDROID_NDK_HOME or install ndk;${NDK_VERSION}."

TOOLCHAIN_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin"
[[ -d "${TOOLCHAIN_BIN}" ]] || fail "NDK LLVM toolchain bin directory not found: ${TOOLCHAIN_BIN}"

ARM64_CLANG="${TOOLCHAIN_BIN}/aarch64-linux-android24-clang"
ARM64_CLANGXX="${TOOLCHAIN_BIN}/aarch64-linux-android24-clang++"
ARM32_CLANG="${TOOLCHAIN_BIN}/armv7a-linux-androideabi24-clang"
ARM32_CLANGXX="${TOOLCHAIN_BIN}/armv7a-linux-androideabi24-clang++"
LLVM_AR="${TOOLCHAIN_BIN}/llvm-ar"

for tool in "${ARM64_CLANG}" "${ARM64_CLANGXX}" "${ARM32_CLANG}" "${ARM32_CLANGXX}" "${LLVM_AR}"; do
    [[ -x "${tool}" ]] || fail "Missing NDK tool: ${tool}"
done

# Ensure Rust Android targets are installed
rustup target add aarch64-linux-android armv7-linux-androideabi

# Idempotent clone / checkout pinned commit
if [[ ! -d "${BUILD_TMP}/.git" ]]; then
    mkdir -p "$(dirname "${BUILD_TMP}")"
    rm -rf "${BUILD_TMP}"
    git clone "${TINYASR_REPO}" "${BUILD_TMP}"
fi
git -C "${BUILD_TMP}" fetch --depth 1 origin "${TINYASR_COMMIT}" || true
git -C "${BUILD_TMP}" checkout --force "${TINYASR_COMMIT}"

INCLUDE_DIR="${BUILD_TMP}/include"
[[ -f "${INCLUDE_DIR}/tinyasr.h" ]] || fail "tinyasr.h not found in ${INCLUDE_DIR}"

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ARM64_CLANG}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="${LLVM_AR}"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="${ARM32_CLANG}"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_AR="${LLVM_AR}"
# tinyasr's 32-bit ARM kernels are hand-written NEON asm; the armv7 Android Rust target does
# not enable NEON in the inline-asm subtarget by default, which makes the integrated assembler
# reject every vld1/vmla/vst1 instruction ("instruction requires: NEON"). Force it on.
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C target-feature=+neon"

build_jni() {
    local abi="$1"
    local triple="$2"
    local cxx="$3"
    local lib_a="${BUILD_TMP}/target/${triple}/release/libtinyasr.a"
    local out_dir="${OUT_BASE}/${abi}"
    local out_so="${out_dir}/libtinyasr_jni.so"

    [[ -f "${lib_a}" ]] || fail "Missing static library: ${lib_a}"
    mkdir -p "${out_dir}"

    # Android has no separate libpthread/libdl (both are part of libc since the minSdk 24
    # baseline); linking -lpthread fails with "unable to find library -lpthread".
    # -static-libstdc++ avoids a runtime dependency on libc++_shared.so because this .so is
    # dropped into jniLibs manually rather than built by externalNativeBuild.
    "${cxx}" \
        -shared -fPIC -O2 -std=c++17 \
        -static-libstdc++ \
        -I "${INCLUDE_DIR}" \
        "${JNI_CPP}" \
        -Wl,--whole-archive "${lib_a}" -Wl,--no-whole-archive \
        -llog -lm \
        -Wl,-z,max-page-size=16384 \
        -o "${out_so}"

    echo "Built ${out_so}"
}

# arm64-v8a is the primary ABI (all current Aura devices): a failure here is fatal.
(
    cd "${BUILD_TMP}"
    cargo build --release --features c-api --target aarch64-linux-android
)
build_jni "arm64-v8a" "aarch64-linux-android" "${ARM64_CLANGXX}"

# armeabi-v7a is best-effort: its hand-written NEON asm can be toolchain-sensitive. A failure
# must not block the whole APK release; 32-bit-only devices simply report TinyASR unavailable
# because TinyAsrNative guards UnsatisfiedLinkError. arm64 devices are unaffected.
ARMV7_OK=0
if (
    cd "${BUILD_TMP}"
    cargo build --release --features c-api --target armv7-linux-androideabi
); then
    ARMV7_OK=1
else
    echo "WARNING: armv7 (armeabi-v7a) TinyASR build failed; shipping arm64-only TinyASR." >&2
fi

if [[ "${ARMV7_OK}" == "1" ]]; then
    if build_jni "armeabi-v7a" "armv7-linux-androideabi" "${ARM32_CLANGXX}"; then
        :
    else
        echo "WARNING: armv7 JNI link failed; shipping arm64-only TinyASR." >&2
        rm -f "${OUT_BASE}/armeabi-v7a/libtinyasr_jni.so"
    fi
else
    rm -f "${OUT_BASE}/armeabi-v7a/libtinyasr_jni.so"
fi

echo "TinyASR Android JNI libraries ready under ${OUT_BASE}"
find "${OUT_BASE}" -name 'libtinyasr_jni.so' -print
