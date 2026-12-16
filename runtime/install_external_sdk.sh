#!/usr/bin/env bash
# Installs a user-downloaded Live2D Cubism SDK for Native into runtime/.cubism-sdk/
# for optional cubism-host / cubism-sdk local builds and testing.
# Official download:
#   https://www.live2d.com/download/cubism-sdk/download-native/
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="${HERE}/.cubism-sdk"

if [[ $# -lt 1 ]]; then
  cat <<'USAGE'
Usage:
  ./install_external_sdk.sh <path-to-sdk.zip | extracted-SDK-dir | core-shared-library>

Download the official Live2D Cubism SDK for Native from:
  https://www.live2d.com/download/cubism-sdk/download-native/
USAGE
  exit 1
fi

SRC="$1"
if [[ ! -e "${SRC}" ]]; then
  echo "Error: '${SRC}' does not exist." >&2
  exit 1
fi

rm -rf "${DEST}"
mkdir -p "${DEST}"

if [[ -f "${SRC}" ]]; then
  case "${SRC}" in
    *.zip|*.ZIP)
      TMP_DIR="$(mktemp -d)"
      trap 'rm -rf "${TMP_DIR}"' EXIT
      unzip -q "${SRC}" -d "${TMP_DIR}"
      CORE_DIR="$(find "${TMP_DIR}" -maxdepth 3 -type d -name "Core" | head -n 1 || true)"
      if [[ -z "${CORE_DIR}" ]]; then
        echo "Error: Could not find a Core/ directory inside '${SRC}'." >&2
        exit 1
      fi
      cp -R "${CORE_DIR}" "${DEST}/Core"
      SDK_ROOT="$(dirname "${CORE_DIR}")"
      for lic in "${SDK_ROOT}"/LICENSE* "${SDK_ROOT}"/*.txt "${SDK_ROOT}"/*.md; do
        [[ -f "${lic}" ]] && cp "${lic}" "${DEST}/" || true
      done
      ;;
    *.so|*.dylib|*.dll|*.a|*.lib)
      mkdir -p "${DEST}/lib"
      cp "${SRC}" "${DEST}/lib/"
      ;;
    *)
      echo "Error: Unsupported file '${SRC}'. Pass a CubismSdkForNative .zip, extracted SDK folder, or Core library." >&2
      exit 1
      ;;
  esac
elif [[ -d "${SRC}" ]]; then
  if [[ -d "${SRC}/Core" ]]; then
    cp -R "${SRC}/Core" "${DEST}/Core"
  elif [[ -d "${SRC}/lib" && -d "${SRC}/include" ]]; then
    cp -R "${SRC}" "${DEST}/Core"
  else
    CORE_DIR="$(find "${SRC}" -maxdepth 3 -type d -name "Core" | head -n 1 || true)"
    if [[ -n "${CORE_DIR}" ]]; then
      cp -R "${CORE_DIR}" "${DEST}/Core"
    else
      mkdir -p "${DEST}/lib"
      cp -R "${SRC}/." "${DEST}/lib/"
    fi
  fi
fi

echo "Installed Live2D Cubism Core into: ${DEST}"
echo ""
echo "Build options:"
echo "  1. Default pure .p2lrt build (no Host layer compiled):"
echo "       cargo build --release"
echo "  2. Optional Host layer with runtime dynamic loading:"
echo "       export CUBISM_SDK_ROOT=\"${DEST}\""
echo "       cargo build --release --features cubism-host"
echo "  3. Optional Host layer linked against Live2DCubismCore at compile time:"
echo "       CUBISM_SDK_ROOT=\"${DEST}\" cargo build --release --features cubism-sdk"
