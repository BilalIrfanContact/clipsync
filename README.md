# ClipSync

Bidirectional clipboard sync (text and images) between Ubuntu (GNOME on Wayland) and Pixel 7a over Tailscale.

## Architecture

- **`daemon/` (`clipsyncd`)** — Tiny Rust background service (`systemd --user`) listening on `ws://0.0.0.0:8765/ws` (over Tailscale) and `unix://$XDG_RUNTIME_DIR/clipsync.sock` (for GNOME Shell). Deduplicates clips by SHA-256 hash to prevent echo loops.
- **`gnome-extension/` (`clipsync@biloo0.local`)** — GNOME Shell 50 extension using `Meta.Selection` and `St.Clipboard` to watch and update the Wayland clipboard natively for both text and images.
- **`android/` (`dev.biloo.clipsync`)** — Minimal Kotlin app using a foreground WebSocket service over Tailscale, Shizuku (`IClipboard` + UID 2000 URI helper) for automatic background copy detection on Android 10–17 without root, and a MediaStore observer that automatically forwards new Pixel screenshots to Ubuntu.

## Setup

### 1. Ubuntu laptop
```bash
./scripts/install-ubuntu.sh
```
Log out and back in once so GNOME Shell discovers the new Wayland extension, then run:
```bash
gnome-extensions enable clipsync@biloo0.local
```

### 2. Pixel 7a
1. Open **Tailscale** and sign into the same account.
2. Open **Shizuku** and start it via Wireless Debugging.
3. Build and install the app (automatically injects your laptop's Tailscale IP and shared token):
```bash
cd android && ./gradlew assembleDebug && cd ..
./scripts/install-phone.sh
```
4. In ClipSync on your Pixel, tap **Grant Shizuku Permission** and **Save & Start Sync**.

## Useful Commands

- Check daemon status/logs: `journalctl --user -u clipsyncd.service -f`
- Config & token: `~/.config/clipsync/config.json`
