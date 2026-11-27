#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${ROOT_DIR}/.tmp/v3_build"
WORK_DIR="${OUT_DIR}/work"

mkdir -p "${OUT_DIR}" "${WORK_DIR}"
rm -rf "${WORK_DIR:?}"/*

# ---- Locate JDK (javac / java) ----
find_jdk_home() {
    if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/javac" ]]; then
        echo "${JAVA_HOME}"
        return 0
    fi
    if [[ -x "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/javac" ]]; then
        echo "/Applications/Android Studio.app/Contents/jbr/Contents/Home"
        return 0
    fi
    if command -v /usr/libexec/java_home >/dev/null 2>&1; then
        local jh
        if jh="$(/usr/libexec/java_home 2>/dev/null)" && [[ -x "${jh}/bin/javac" ]]; then
            echo "${jh}"
            return 0
        fi
    fi
    if command -v javac >/dev/null 2>&1; then
        local jc
        jc="$(command -v javac)"
        if "${jc}" -version >/dev/null 2>&1; then
            echo "$(cd "$(dirname "${jc}")/.." && pwd)"
            return 0
        fi
    fi
    return 1
}

# ---- Locate Android SDK ----
find_android_sdk() {
    for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${HOME}/Library/Android/sdk" "${HOME}/Android/Sdk"; do
        if [[ -n "${candidate}" && -d "${candidate}/platforms" ]]; then
            echo "${candidate}"
            return 0
        fi
    done
    return 1
}

JDK_HOME="$(find_jdk_home)" || { echo "ERROR: Could not locate a working JDK (javac)." >&2; exit 1; }
ANDROID_SDK="$(find_android_sdk)" || { echo "ERROR: Could not locate Android SDK." >&2; exit 1; }

export JAVA_HOME="${JDK_HOME}"
export PATH="${JDK_HOME}/bin:${PATH}"

ANDROID_JAR=""
for api in 36 35 34 33; do
    if [[ -f "${ANDROID_SDK}/platforms/android-${api}/android.jar" ]]; then
        ANDROID_JAR="${ANDROID_SDK}/platforms/android-${api}/android.jar"
        break
    fi
done
if [[ -z "${ANDROID_JAR}" ]]; then
    ANDROID_JAR="$(find "${ANDROID_SDK}/platforms" -maxdepth 2 -name android.jar | sort -V | tail -n 1)"
fi
[[ -f "${ANDROID_JAR}" ]] || { echo "ERROR: android.jar not found in ${ANDROID_SDK}/platforms" >&2; exit 1; }

D8_BIN="$(find "${ANDROID_SDK}/build-tools" -maxdepth 2 -name d8 -type f 2>/dev/null | sort -V | tail -n 1)"
if [[ -z "${D8_BIN}" && -x "${ANDROID_SDK}/cmdline-tools/latest/bin/d8" ]]; then
    D8_BIN="${ANDROID_SDK}/cmdline-tools/latest/bin/d8"
fi
[[ -x "${D8_BIN}" ]] || { echo "ERROR: d8 not found in ${ANDROID_SDK}" >&2; exit 1; }

# ---- Locate Android NDK aarch64 clang ----
NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}" ]]; then
    NDK_DIR="$(find "${ANDROID_SDK}/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -n 1)"
fi
[[ -d "${NDK_DIR}" ]] || { echo "ERROR: Android NDK not found under ${ANDROID_SDK}/ndk" >&2; exit 1; }

NDK_BIN_DIR="$(find "${NDK_DIR}/toolchains/llvm/prebuilt" -maxdepth 2 -name bin -type d | head -n 1)"
CLANG_BIN=""
for api in 29 30 28 26 31 33 34 35; do
    if [[ -x "${NDK_BIN_DIR}/aarch64-linux-android${api}-clang" ]]; then
        CLANG_BIN="${NDK_BIN_DIR}/aarch64-linux-android${api}-clang"
        break
    fi
done
[[ -x "${CLANG_BIN}" ]] || { echo "ERROR: aarch64-linux-android*-clang not found in ${NDK_BIN_DIR}" >&2; exit 1; }
STRIP_BIN="${NDK_BIN_DIR}/llvm-strip"

echo "JDK_HOME   : ${JDK_HOME}"
echo "ANDROID_JAR: ${ANDROID_JAR}"
echo "D8_BIN     : ${D8_BIN}"
echo "CLANG_BIN  : ${CLANG_BIN}"

# ---- 1. Build uinput_touch (ARM64 Android binary) ----
echo "[1/2] Compiling uinput_touch.c -> ${OUT_DIR}/uinput_touch"
"${CLANG_BIN}" \
    -Os -Wall -Wextra -Werror \
    -fPIE -pie \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -o "${OUT_DIR}/uinput_touch" \
    "${SCRIPT_DIR}/uinput_touch.c" \
    -lm
if [[ -x "${STRIP_BIN}" ]]; then
    "${STRIP_BIN}" --strip-all "${OUT_DIR}/uinput_touch"
fi
chmod 755 "${OUT_DIR}/uinput_touch"

# ---- 2. Build V3DisplayDaemon.java -> v3_daemon.dex ----
echo "[2/2] Compiling V3DisplayDaemon.java -> ${OUT_DIR}/v3_daemon.dex"
mkdir -p "${WORK_DIR}/classes" "${WORK_DIR}/dex"
"${JDK_HOME}/bin/javac" \
    -source 11 -target 11 \
    -Xlint:all,-deprecation,-options \
    -cp "${ANDROID_JAR}" \
    -d "${WORK_DIR}/classes" \
    "${SCRIPT_DIR}/V3DisplayDaemon.java"

"${D8_BIN}" \
    --release \
    --min-api 29 \
    --lib "${ANDROID_JAR}" \
    --output "${WORK_DIR}/dex" \
    "${WORK_DIR}/classes"/*.class

cp "${WORK_DIR}/dex/classes.dex" "${OUT_DIR}/v3_daemon.dex"
chmod 644 "${OUT_DIR}/v3_daemon.dex"

# ---- 3. Verify artifacts ----
echo ""
echo "=== Build Verification ==="
file "${OUT_DIR}/uinput_touch" "${OUT_DIR}/v3_daemon.dex"
echo ""
for f in "${OUT_DIR}/uinput_touch" "${OUT_DIR}/v3_daemon.dex"; do
    size="$(wc -c < "${f}" | tr -d ' ')"
    sha="$(shasum -a 256 "${f}" | awk '{print $1}')"
    printf "%-32s size=%-8s sha256=%s\n" "$(basename "${f}")" "${size}" "${sha}"
done

# Sanity check ELF & DEX types
file "${OUT_DIR}/uinput_touch" | grep -q "ELF 64-bit LSB.*ARM aarch64" || { echo "ERROR: uinput_touch is not ARM64 ELF" >&2; exit 1; }
file "${OUT_DIR}/v3_daemon.dex" | grep -qi "Dalvik dex" || { echo "ERROR: v3_daemon.dex is not a Dalvik dex file" >&2; exit 1; }

echo "BUILD_OK"
