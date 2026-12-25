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
CLI_LINK="$BIN_DIR/p2l"
LEGACY_CLI_LINK="$BIN_DIR/psd2live"

MODE="install"
WITH_DESKTOP=1
WITH_MIME=1
WITH_PATH=1

usage() {
	cat <<'EOF'
Usage: ./install-desktop.sh [OPTIONS]

Install or remove user-level Linux desktop integration for PSD2Live (no root required).

Options:
  --uninstall    Remove desktop entry, icon, MIME type, and ~/.local/bin/{p2l,psd2live} symlinks
  --no-desktop   Skip creating ~/.local/share/applications/psd2live.desktop and icon
  --no-mime      Skip registering .psd2live and .p2l file associations
  --no-path      Skip creating ~/.local/bin/{p2l,psd2live} CLI symlinks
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

is_psd2live_symlink_target() {
	local target="$1"
	[[ "$target" == "$APP_BIN" || "$target" == *"/bin/PSD2Live" || "$target" == *"/Contents/MacOS/PSD2Live" ]]
}

# Escapes a path for use inside double quotes in a FreeDesktop .desktop Exec= value:
# desktop string unescaping runs first (\\ -> \), then Exec quoted argument unescaping, plus % -> %%.
escape_desktop_exec() {
	local input="$1"
	local out=""
	local i ch
	for ((i = 0; i < ${#input}; i++)); do
		ch="${input:i:1}"
		case "$ch" in
			\\) out+='\\\\' ;;
			\"|\`|\$) out+='\\'"$ch" ;;
			%) out+='%%' ;;
			*) out+="$ch" ;;
		esac
	done
	printf '%s' "$out"
}

if [[ "$MODE" == "uninstall" ]]; then
	rm -f "$DESKTOP_FILE" "$ICON_DST" "$MIME_DST"
	for link in "$CLI_LINK" "$LEGACY_CLI_LINK"; do
		if [[ -L "$link" ]]; then
			target="$(readlink "$link" || true)"
			if is_psd2live_symlink_target "$target"; then
				rm -f "$link"
			fi
		fi
	done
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
	escaped_bin="$(escape_desktop_exec "$APP_BIN")"
	{
		cat <<EOF
[Desktop Entry]
Type=Application
Name=PSD2Live
Comment=Automated Live2D Rigging Pipeline
Exec="$escaped_bin" %F
Icon=psd2live
Terminal=false
Categories=Graphics;2DGraphics;
StartupWMClass=io-github-psd2live-MainKt
EOF
		if [[ "$WITH_MIME" -eq 1 ]]; then
			printf 'MimeType=application/x-psd2live;\n'
		fi
	} > "$DESKTOP_FILE"
	echo "Installed desktop entry: $DESKTOP_FILE"
fi

if [[ "$WITH_MIME" -eq 1 && -f "$MIME_SRC" ]]; then
	mkdir -p "$(dirname "$MIME_DST")"
	cp -f "$MIME_SRC" "$MIME_DST"
	echo "Registered .psd2live and .p2l MIME types: $MIME_DST"
fi

if [[ "$WITH_PATH" -eq 1 ]]; then
	mkdir -p "$BIN_DIR"
	for link in "$CLI_LINK" "$LEGACY_CLI_LINK"; do
		if [[ -L "$link" ]]; then
			target="$(readlink "$link" || true)"
			if is_psd2live_symlink_target "$target"; then
				ln -sfn "$APP_BIN" "$link"
				echo "Updated CLI symlink: $link -> $APP_BIN"
			else
				echo "Skipped $link (symlink points to another target: $target)." >&2
			fi
		elif [[ -e "$link" ]]; then
			echo "Skipped $link (regular file already exists)." >&2
		else
			ln -sfn "$APP_BIN" "$link"
			echo "Installed CLI symlink: $link -> $APP_BIN"
		fi
	done
	if [[ -L "$CLI_LINK" && "$(readlink "$CLI_LINK" || true)" == "$APP_BIN" ]]; then
		case ":$PATH:" in
			*":$BIN_DIR:"*) ;;
			*) echo "Note: add $BIN_DIR to your PATH (e.g. export PATH=\"\$HOME/.local/bin:\$PATH\") to run 'p2l' directly." ;;
		esac
	fi
fi

refresh_caches
