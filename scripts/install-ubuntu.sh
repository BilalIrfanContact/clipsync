#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
EXT_UUID="clipsync@biloo0.local"
EXT_DIR="$HOME/.local/share/gnome-shell/extensions/$EXT_UUID"

echo "==> Building clipsyncd (release)..."
cargo build --release --manifest-path "$ROOT/daemon/Cargo.toml"

mkdir -p "$HOME/.local/bin"
install -m 0755 "$ROOT/daemon/target/release/clipsyncd" "$HOME/.local/bin/clipsyncd"

echo "==> Installing systemd user service..."
mkdir -p "$HOME/.config/systemd/user"
cp "$ROOT/scripts/clipsyncd.service" "$HOME/.config/systemd/user/clipsyncd.service"
systemctl --user daemon-reload
systemctl --user enable --now clipsyncd.service

echo "==> Installing GNOME Shell extension ($EXT_UUID)..."
TMP_PACK="$(mktemp -d)"
trap 'rm -rf "$TMP_PACK"' EXIT
gnome-extensions pack "$ROOT/gnome-extension" --force --out-dir "$TMP_PACK"
gnome-extensions install --force "$TMP_PACK/${EXT_UUID}.shell-extension.zip"
gnome-extensions enable "$EXT_UUID" || true

echo ""
echo "==> Done! Current status:"
systemctl --user --no-pager status clipsyncd.service | head -n 12 || true
echo ""
echo "==> Config (~/.config/clipsync/config.json):"
cat "$HOME/.config/clipsync/config.json" || true
