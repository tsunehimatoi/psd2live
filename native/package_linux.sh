#!/usr/bin/env bash
# Helper script to package PSD2Live for Linux distribution.
# PSD2Live never bundles or redistributes proprietary Live2D Cubism SDK binaries.
# Users who want official Cubism Core comparison preview can install their own
# downloaded Cubism SDK locally inside Settings, via CLI (`psd2live cubism --install`),
# or via CUBISM_SDK_ROOT.
#
# Usage:
#   ./native/package_linux.sh

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

if [[ $# -gt 0 ]]; then
  echo "Unknown arguments: $*" >&2
  echo "Usage: $0" >&2
  exit 1
fi

echo "=================================================="
echo " PSD2Live Linux Package Helper"
echo "=================================================="

if [[ ! -f "$REPO_ROOT/build.gradle.kts" ]]; then
  echo "[ERROR] Cannot find build.gradle.kts. Run from repository root." >&2
  exit 1
fi

cd "$REPO_ROOT"

run_gradle() {
  bash ./gradlew "$@"
}

find_uber_jar() {
  local candidate=""
  shopt -s nullglob
  for candidate in "$REPO_ROOT/build/compose/jars"/*-linux-*.jar \
                   "$REPO_ROOT/build/compose/jars"/*.jar; do
    if [[ -f "$candidate" ]]; then
      echo "$candidate"
      shopt -u nullglob
      return 0
    fi
  done
  shopt -u nullglob
  return 1
}

find_install_start_script() {
  local candidate=""
  shopt -s nullglob
  for candidate in "$REPO_ROOT/build/install"/*/bin/psd2live \
                   "$REPO_ROOT/build/install"/*/bin/*; do
    if [[ -f "$candidate" && "$candidate" != *.bat ]]; then
      echo "$candidate"
      shopt -u nullglob
      return 0
    fi
  done
  shopt -u nullglob
  return 1
}

LAUNCH_MODE=""
JAR_PATH=""
INSTALL_BIN=""
INSTALL_ROOT=""

echo "[1/3] Building runnable Linux artifact with Gradle..."

if run_gradle clean packageUberJarForCurrentOS -x test; then
  if JAR_PATH="$(find_uber_jar)"; then
    LAUNCH_MODE="uberjar"
    echo " Built uber jar via packageUberJarForCurrentOS"
  fi
fi

if [[ -z "$LAUNCH_MODE" ]]; then
  echo " packageUberJarForCurrentOS did not produce a jar; trying packageReleaseUberJarForCurrentOS..."
  if run_gradle packageReleaseUberJarForCurrentOS -x test; then
    if JAR_PATH="$(find_uber_jar)"; then
      LAUNCH_MODE="uberjar"
      echo " Built uber jar via packageReleaseUberJarForCurrentOS"
    fi
  fi
fi

if [[ -z "$LAUNCH_MODE" ]]; then
  echo " Uber jar packaging unavailable; falling back to installDist..."
  run_gradle installDist -x test
  if INSTALL_BIN="$(find_install_start_script)"; then
    INSTALL_ROOT="$(cd "$(dirname "$INSTALL_BIN")/.." && pwd)"
    LAUNCH_MODE="installdist"
    echo " Built installDist at $INSTALL_ROOT"
  else
    echo "[ERROR] Could not build a runnable artifact (uber jar or installDist)." >&2
    exit 1
  fi
fi

if [[ "$LAUNCH_MODE" == "uberjar" ]]; then
  echo " Found runnable JAR: $JAR_PATH"
fi

DIST_DIR="$REPO_ROOT/dist/linux-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$DIST_DIR"

echo "[2/3] Packaging..."

if [[ "$LAUNCH_MODE" == "uberjar" ]]; then
  cp "$JAR_PATH" "$DIST_DIR/psd2live.jar"
  cat > "$DIST_DIR/psd2live.sh" << 'LAUNCHER_EOF'
#!/bin/bash
# PSD2Live launcher for Linux (Compose Desktop uber jar)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if ! command -v java &> /dev/null; then
    echo "Error: Java not found. Please install JDK 25 or later." >&2
    exit 1
fi

exec java \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=15 \
    -XX:+UseCompactObjectHeaders \
    -XX:MaxRAMPercentage=50 \
    --enable-native-access=ALL-UNNAMED \
    --sun-misc-unsafe-memory-access=allow \
    -Dfile.encoding=UTF-8 \
    -Dsun.java2d.uiScale.enabled=true \
    -jar psd2live.jar "$@"
LAUNCHER_EOF
else
  cp -a "$INSTALL_ROOT/." "$DIST_DIR/"
  START_REL="bin/$(basename "$INSTALL_BIN")"
  cat > "$DIST_DIR/psd2live.sh" << LAUNCHER_EOF
#!/bin/bash
# PSD2Live launcher for Linux (Gradle installDist start script)

SCRIPT_DIR="\$(cd "\$(dirname "\${BASH_SOURCE[0]}")" && pwd)"
cd "\$SCRIPT_DIR"

exec "\$SCRIPT_DIR/$START_REL" "\$@"
LAUNCHER_EOF
  chmod +x "$DIST_DIR/$START_REL" 2>/dev/null || true
fi

chmod +x "$DIST_DIR/psd2live.sh"

cat > "$DIST_DIR/README.txt" << 'README_EOF'
PSD2Live for Linux
==================

Launch:
  ./psd2live.sh

Requirements:
- JDK 25 or later

Optional Cubism SDK Comparison Preview:
  PSD2Live never bundles or distributes proprietary Live2D Cubism SDK files.
  The built-in p2lrt runtime powers live preview out of the box.

  To enable official Cubism Core comparison preview:
  1. Download Cubism SDK for Native from https://www.live2d.com/download/cubism-sdk/download-native/
  2. In PSD2Live, open Settings -> Preview -> Install Cubism SDK and select the downloaded .zip or folder
     (or run `./psd2live.sh cubism --install /path/to/CubismSdkForNative.zip`).

For more information, visit:
  https://github.com/tsunehimatoi/psd2live

License: GNU GPL v3
README_EOF

echo "[3/3] Package complete!"
echo ""
echo " Output: $DIST_DIR"
echo " Mode:   $LAUNCH_MODE"
echo " Launch: cd $DIST_DIR && ./psd2live.sh"
echo "=================================================="
