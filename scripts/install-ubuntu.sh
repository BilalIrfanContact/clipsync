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
mkdir -p "$HOME/.local/share/gnome-shell/extensions"
rm -rf "$EXT_DIR"
ln -s "$ROOT/gnome-extension" "$EXT_DIR"

# Enable via gsettings (takes effect immediately if GNOME Shell knows it, or on next Wayland login).
CURRENT_EXTS="$(gsettings get org.gnome.shell enabled-extensions)"
if [[ "$CURRENT_EXTS" != *"$EXT_UUID"* ]]; then
  if [[ "$CURRENT_EXTS" == "@as []" || "$CURRENT_EXTS" == "[]" ]]; then
    gsettings set org.gnome.shell enabled-extensions "['$EXT_UUID']"
  else
    gsettings set org.gnome.shell enabled-extensions "${CURRENT_EXTS%]}, '$EXT_UUID']"
  fi
fi
gnome-extensions enable "$EXT_UUID" 2>/dev/null || echo "Note: Log out and back in once so GNOME Wayland loads the new extension."

echo ""
echo "==> Done! Current status:"
systemctl --user --no-pager status clipsyncd.service | head -n 12 || true
echo ""
echo "==> Config (~/.config/clipsync/config.json):"
cat "$HOME/.config/clipsync/config.json" || true
