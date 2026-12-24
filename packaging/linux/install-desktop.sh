#!/usr/bin/env bash
# Optional user-level desktop, MIME (.psd2live / .p2l), and CLI integration for the Linux portable archive.
# Installs under ~/.local (no root required) and never touches system directories.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_BIN="$SCRIPT_DIR/bin/PSD2Live"
APP_ICON="$SCRIPT_DIR/lib/PSD2Live.png"
MIME_SRC="$SCRIPT_DIR/psd2live-mime.xml"

DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
BIN_DIR="$HOME/.local/bin"
DESKTOP_FILE="$DATA_HOME/applications/psd2live.desktop"
ICON_DST="$DATA_HOME/icons/hicolor/256x256/apps/psd2live.png"
MIME_DST="$DATA_HOME/mime/packages/psd2live.xml"
CLI_LINK="$BIN_DIR/psd2live"

MODE="install"
WITH_DESKTOP=1
WITH_MIME=1
WITH_PATH=1

usage() {
	cat <<'EOF'
Usage: ./install-desktop.sh [OPTIONS]

Install or remove user-level Linux desktop integration for PSD2Live (no root required).

Options:
  --uninstall    Remove desktop entry, icon, MIME type, and ~/.local/bin/psd2live symlink
  --no-desktop   Skip creating ~/.local/share/applications/psd2live.desktop and icon
  --no-mime      Skip registering .psd2live and .p2l file associations
  --no-path      Skip creating ~/.local/bin/psd2live CLI symlink
  -h, --help     Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
	case "$1" in
		--uninstall) MODE="uninstall"; shift ;;
		--no-desktop) WITH_DESKTOP=0; shift ;;
		--no-mime) WITH_MIME=0; shift ;;
		--no-path) WITH_PATH=0; shift ;;
		-h|--help) usage; exit 0 ;;
		*) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
	esac
done

refresh_caches() {
	if command -v update-mime-database >/dev/null 2>&1 && [[ -d "$DATA_HOME/mime" ]]; then
		update-mime-database "$DATA_HOME/mime" >/dev/null 2>&1 || true
	fi
	if command -v update-desktop-database >/dev/null 2>&1 && [[ -d "$DATA_HOME/applications" ]]; then
		update-desktop-database "$DATA_HOME/applications" >/dev/null 2>&1 || true
	fi
}

if [[ "$MODE" == "uninstall" ]]; then
	rm -f "$DESKTOP_FILE" "$ICON_DST" "$MIME_DST"
	if [[ -L "$CLI_LINK" ]]; then
		target="$(readlink "$CLI_LINK" || true)"
		if [[ "$target" == *"PSD2Live"* ]]; then
			rm -f "$CLI_LINK"
		fi
	fi
	refresh_caches
	echo "Removed PSD2Live user desktop integration."
	exit 0
fi

if [[ ! -x "$APP_BIN" ]]; then
	echo "PSD2Live launcher not found at $APP_BIN" >&2
	exit 1
fi

if [[ "$WITH_DESKTOP" -eq 1 ]]; then
	mkdir -p "$(dirname "$DESKTOP_FILE")"
	if [[ -f "$APP_ICON" ]]; then
		mkdir -p "$(dirname "$ICON_DST")"
		cp -f "$APP_ICON" "$ICON_DST"
	fi
	mime_line=""
	if [[ "$WITH_MIME" -eq 1 ]]; then
		mime_line="MimeType=application/x-psd2live;"
	fi
	cat > "$DESKTOP_FILE" <<EOF
[Desktop Entry]
Type=Application
Name=PSD2Live
Comment=Automated Live2D Rigging Pipeline
Exec="$APP_BIN" %F
Icon=psd2live
Terminal=false
Categories=Graphics;2DGraphics;
StartupWMClass=io-github-psd2live-MainKt
$mime_line
EOF
	echo "Installed desktop entry: $DESKTOP_FILE"
fi

if [[ "$WITH_MIME" -eq 1 && -f "$MIME_SRC" ]]; then
	mkdir -p "$(dirname "$MIME_DST")"
	cp -f "$MIME_SRC" "$MIME_DST"
	echo "Registered .psd2live and .p2l MIME types: $MIME_DST"
fi

if [[ "$WITH_PATH" -eq 1 ]]; then
	mkdir -p "$BIN_DIR"
	if [[ -e "$CLI_LINK" && ! -L "$CLI_LINK" ]]; then
		echo "Skipped $CLI_LINK (regular file already exists)." >&2
	else
		ln -sfn "$APP_BIN" "$CLI_LINK"
		echo "Installed CLI symlink: $CLI_LINK -> $APP_BIN"
		case ":$PATH:" in
			*":$BIN_DIR:"*) ;;
			*) echo "Note: add $BIN_DIR to your PATH (e.g. export PATH=\"\$HOME/.local/bin:\$PATH\") to run 'psd2live' directly." ;;
		esac
	fi
fi

refresh_caches
