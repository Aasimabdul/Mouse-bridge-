<div align="center">

# Bridge

**Your Android phone as a mouse and keyboard for Windows.**

Small, offline, no ads, no accounts.

[Download the latest release](../../releases/latest)

</div>

## Screenshots

| Touchpad (dark) | More menu | Keyboard |
|:---:|:---:|:---:|
| <img src="docs/screenshots/touchpad-dark.png" width="240" alt="Dark full-screen touchpad"> | <img src="docs/screenshots/more.png" width="240" alt="More menu"> | <img src="docs/screenshots/keyboard.png" width="240" alt="Keyboard with PC keys"> |

| Touchpad (light) | Connection info | Choose connection |
|:---:|:---:|:---:|
| <img src="docs/screenshots/touchpad-light.png" width="240" alt="Light touchpad"> | <img src="docs/screenshots/connection-info.png" width="240" alt="Connection info"> | <img src="docs/screenshots/choose-connection.png" width="240" alt="USB, Wi-Fi or Bluetooth"> |

<img src="docs/screenshots/media-keys.png" width="240" alt="Media and slide keys">

<sub>Captured automatically on an Android emulator with a demo PC.</sub>

## Install

**PC (Windows):** extract the Windows zip and run `install.bat`. That is all: Bridge starts in the background and again every time Windows starts. It asks once whether to allow Wi-Fi.

**Phone (Android 8+):** install the APK and open Bridge.

## Connect

| | How |
|---|---|
| **USB** | Turn on *USB debugging* (needs `adb` on the PC) or *USB tethering*. Connects by itself. |
| **Wi-Fi** | Same network. Allow Wi-Fi on the PC, then **More → Choose PC → Wi-Fi**, pick the PC and enter its Wi-Fi key once. |
| **Bluetooth** | Pair the phone and PC in their settings, then **More → Choose PC → Bluetooth**. |

> Wi-Fi traffic is encrypted with AES-256-GCM. Keep the Wi-Fi key private.

## Touch controls

| Gesture | Action |
|---|---|
| Move one finger | Move the pointer |
| Tap | Left click |
| Double-tap and hold | Drag |
| Long-press or two-finger tap | Right click |
| Three-finger tap | Middle click |
| Two-finger swipe | Scroll up, down or sideways |

**More → Keyboard** types with your phone keyboard and adds Esc, Tab, Ctrl, Alt, Shift, Win, arrows, F1–F12, Copy, Paste, Undo, Alt+Tab and more. Ctrl, Alt, Shift and Win apply to the next key only.

## More menu

- **Media & slides**: play/pause, next, previous, volume, mute, start and control a slideshow.
- **Send clipboard to PC**: copy on the phone, send, paste on the PC.
- **Pointer speed** and **scroll direction**.

## Limits

- Windows does not let Bridge type into apps running as Administrator, and Ctrl+Alt+Del cannot be sent.
- The app and the Windows receiver should be the same version.

## Build

```sh
# Windows receiver (Rust, needs MinGW-w64)
rustup target add x86_64-pc-windows-gnu
cargo build --release --target x86_64-pc-windows-gnu --manifest-path receiver/Cargo.toml

# Android app (JDK 17, Gradle 8.9)
gradle assembleRelease
```

The network protocol is described in [PROTOCOL.md](PROTOCOL.md).
