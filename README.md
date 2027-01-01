<div align="center">

# Bridge

**Your Android phone as a mouse and keyboard for Windows and Android.**

Small, offline, no ads, no accounts.

[Download the latest release](../../releases/latest)

</div>

## Screenshots

| Touchpad and mouse buttons | More menu | Windows keyboard |
|:---:|:---:|:---:|
| <img src="docs/screenshots/touchpad-dark.png" width="240" alt="Dark full-screen touchpad"> | <img src="docs/screenshots/more.png" width="240" alt="More menu"> | <img src="docs/screenshots/keyboard.png" width="240" alt="Full Windows keyboard"> |

| Touchpad (light) | Connection info | Connect device |
|:---:|:---:|:---:|
| <img src="docs/screenshots/touchpad-light.png" width="240" alt="Light touchpad"> | <img src="docs/screenshots/connection-info.png" width="240" alt="Connection info"> | <img src="docs/screenshots/choose-connection.png" width="240" alt="USB, Wi-Fi or Bluetooth"> |

<img src="docs/screenshots/media-keys.png" width="240" alt="Media and slide keys"> <img src="docs/screenshots/code.png" width="240" alt="Enter the 4-digit code">

<sub>Captured automatically on an Android emulator with a demo PC.</sub>

## Install

**PC (Windows):** extract the Windows zip, run `install.bat` and allow the Windows prompt. A window with the 4-digit code opens; later, open **Bridge** from the desktop or Start menu to see it again. That is all: Bridge is installed as a service, starts with Windows and also works on the lock screen, sign-in screen and screen saver.

**Phone (Android 8+):** install the APK and open Bridge.

## Control another Android device

Install the **Bridge Receiver** APK on the phone, tablet or TV box you want to control (Android 8+).

1. Open it, tap **Open Accessibility settings** and turn on **Bridge Receiver**. On Android 13+, if it is greyed out: **App info → ⋮ → Allow restricted settings**, then try again.
2. Put both devices on the same Wi-Fi (or use a hotspot).
3. Keep Bridge Receiver open. On your phone: **More → Connect device**, tap the device and type the **4-digit code** it shows.

| On your phone | On the Android device |
|---|---|
| Tap / Left | Tap (hold Left to long-press) |
| Hold Left and move | Drag (it plays when you let go) |
| Right click, Esc | Back |
| Middle click, Win | Home |
| Alt+Tab | Recent apps |
| Scroll | Swipe at the pointer |
| Keyboard, media keys, Send clipboard | Type, control media, copy |

Only Wi-Fi/hotspot is supported for Android (no Bluetooth). Below Android 13, typing rewrites the text box and some apps ignore it; arrow keys move focus on Android 13+ only.

## Connect

| | How |
|---|---|
| **USB** | Turn on *USB debugging* (needs `adb` on the PC) or *USB tethering*. Connects by itself. |
| **Wi-Fi** | Same network. **More → Connect device**, tap your PC, then type the **4-digit code** shown by Bridge on the PC (first time only; USB too). |
| **Bluetooth** | Pair the phone and PC in their settings, then **More → Connect device → Bluetooth**. |

> Wi-Fi traffic is encrypted automatically. Only phones that entered the code can connect; **Forget paired phones** in the tray menu removes them.

## Touch controls

| Gesture | Action |
|---|---|
| Move one finger | Move the pointer |
| Tap | Left click |
| Double-tap and hold | Drag |
| Long-press or two-finger tap | Right click |
| Three-finger tap | Middle click |
| Two-finger swipe | Scroll up, down or sideways |

Above the pad are **Left**, **Middle** and **Right** buttons (hold to drag), and a scroll strip sits beside it.

## More menu

- **Connect device**: PCs on your Wi-Fi, USB, Bluetooth or an IP address.
- **Windows keyboard**: a full PC keyboard in landscape with Esc, F1–F12, Ctrl, Win, Alt, arrows and more. Ctrl, Alt, Shift and Win apply to the next key only; tap Win twice for the Start menu.
- **Air mouse**: hold the phone like a TV remote and turn it to move the pointer. Touch still works. Also on the **Air** button.
- **Media & slides**: play/pause, next, previous, volume, mute, slideshow.
- **Send clipboard to PC**, **pointer speed**, **scroll direction**, **theme**.
- **Stay on lock screen**: the app stays usable over the phone's lock screen (clipboard sending is blocked while locked).

## Limits

- A sleeping or hibernating PC cannot be woken or controlled.
- Bridge runs as a Windows service with full rights, so only allow your own phone.
- Characters that are not on the PC keyboard layout cannot be typed; use Send clipboard.
- Ctrl+Alt+Del cannot be sent.
- The app and the Windows receiver should be the same version.

## Build

```sh
# Windows receiver (Rust, needs MinGW-w64)
rustup target add x86_64-pc-windows-gnu
cargo build --release --target x86_64-pc-windows-gnu --manifest-path receiver/Cargo.toml

# Android apps: controller and receiver (JDK 17, Gradle 8.9)
gradle assembleRelease
```

The network protocol is described in [PROTOCOL.md](PROTOCOL.md).
