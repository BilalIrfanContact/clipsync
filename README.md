# ClipSync

Automatic, bidirectional clipboard sync for **text and images** between **Ubuntu (GNOME on Wayland)** and **Android** over **Tailscale**—so copying on your laptop lets you paste on your phone and vice versa, even when your phone is on mobile data.

## How it works

```text
Ubuntu (GNOME Wayland)                           Android (Pixel / Android 10–17)
──────────────────────                           ───────────────────────────────
GNOME Shell extension (Meta.Selection)
        │  Unix socket (newline JSON)
        ▼
clipsyncd (Rust daemon, ~1 MB RAM)  ◀═══ WS ═══▶ ClipSync app (Foreground Service)
        port 8765 over Tailscale                    ├── Shizuku (background clipboard)
                                                    └── ScreenshotWatcher (MediaStore)
```

Both GNOME on Wayland and Android 10+ block regular background apps from reading your clipboard. ClipSync solves each side directly without root or cloud relays:

- **Ubuntu (`daemon/` + `gnome-extension/`):** A lightweight Rust service (`clipsyncd`) runs under `systemd --user` and pairs with a small GNOME Shell extension that listens to `Meta.Selection` and updates `St.Clipboard` natively for text and PNG/JPEG/WebP images.
- **Android (`android/`):** A minimal Kotlin app stays connected to your laptop's Tailscale IP over a single WebSocket. It uses **Shizuku** (via Wireless Debugging, no root) to watch Android's clipboard in the background, plus a `MediaStore` observer so newly captured screenshots sync to your laptop automatically.
- **Zero echo loops:** Every clip is hashed (`SHA-256` of `mime:bytes`) on both ends so incoming updates are never bounced back.
- **Private by default:** Traffic stays inside your encrypted Tailscale tailnet and requires a randomly generated bearer token stored in `~/.config/clipsync/config.json`.

## Prerequisites

- **Tailscale** installed and signed into the same account on both Ubuntu and Android.
- **Shizuku** installed and running via Wireless Debugging on Android (only needs a quick restart after a phone reboot).
- **Ubuntu (GNOME 45–50 on Wayland)** with Rust (`cargo`) to build the daemon.
- **Android build tools** (`JDK 17+`, Android SDK platform 35, and `adb`) to compile and install the APK.

## Setup

### 1. Ubuntu laptop

```bash
./scripts/install-ubuntu.sh
```

This builds `clipsyncd`, installs and starts the `clipsyncd.service` user unit, generates `~/.config/clipsync/config.json` with a random token, and symlinks the GNOME extension into `~/.local/share/gnome-shell/extensions/clipsync@biloo0.local`.

Because GNOME on Wayland only discovers newly added extensions on login, **log out and log back in once**, then enable it:

```bash
gnome-extensions enable clipsync@biloo0.local
```

### 2. Android phone

Build the APK, plug your phone in with USB Debugging enabled, and run the installer script:

```bash
cd android && ./gradlew assembleDebug && cd ..
./scripts/install-phone.sh
```

`install-phone.sh` installs the APK, grants the notification and media permissions, and automatically pre-fills your laptop's Tailscale IP and shared token. Inside ClipSync on your phone, tap **Grant Shizuku Permission** → **Allow all the time** and you're done.

## Useful commands

```bash
# Watch live sync logs on Ubuntu
journalctl --user -u clipsyncd.service -f

# View or edit your token, bind address, or max payload size (default 15 MiB)
cat ~/.config/clipsync/config.json

# Run Rust unit tests
cargo test --manifest-path daemon/Cargo.toml
```

## License

MIT
