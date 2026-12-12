# Mouse

A lightweight Android touchpad for controlling a Windows PC over a trusted local Wi-Fi network.

## Size targets

- Windows receiver: **under 5 MB**.
- Android APK: **under 3 MB**.

GitHub Actions enforces these limits and fails the build if either artifact reaches its limit. Actual sizes must be checked in the workflow results; they are not claimed until CI passes.

## Touch controls

- Move one finger to move the pointer.
- Tap to left-click.
- Long-press to right-click.
- Use two fingers to scroll.
- Tap the tiny circle in the corner to cycle themes.

The touch surface contains no labels, menus, or extra button names. The launcher app name is **Mouse**.

## Build

Android release APK (JDK 17 and Gradle 8.9):

```sh
gradle --no-daemon assembleRelease
```

Windows receiver (Go 1.22+ on Windows):

```powershell
cd receiver
go build -trimpath -ldflags="-s -w" -o ../MouseBridge-Receiver.exe .
```

Build workflows upload temporary artifacts. These are not signed or published releases.

## Connection

- UDP 5001: local discovery.
- TCP 5000: 7-byte mouse packets.

See [PROTOCOL.md](PROTOCOL.md). The prototype has no authentication or encryption. Use it only on a trusted private network; do not expose these ports to the internet.

## Status

Early implementation. USB OTG mouse-HID mode and real-device end-to-end testing are not complete. Do not treat the project as release-ready until both workflows pass and the app is tested on a real Android phone and Windows PC.
