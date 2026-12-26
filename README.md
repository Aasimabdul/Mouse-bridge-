# Mouse

A minimal, low-latency Android touchpad with an invisible, sub-2 MB Windows USB receiver — designed for a plug-and-play experience over USB first (Bluetooth and Wi-Fi planned next).

## Size & resource targets

- **Windows receiver (`MouseBridge-Receiver.exe`)**: pure Win32 C, **under 2 MB** (~57 KB), no console window, low RAM (~1–2 MB), zero external runtime dependencies.
- **Android app (`Mouse`)**: native Android `View`, **under 3 MB** (~20–25 KB).

## Touch controls

- **One finger move**: move pointer (sub-pixel smoothing enabled).
- **Tap**: left-click.
- **Double-tap & hold/move**: left-button drag-and-drop.
- **Long-press**: right-click (with subtle haptic pulse).
- **Two-finger tap**: right-click.
- **Two-finger move**: vertical scroll.
- **Corner dot**: cycles color theme on tap. Hollow/dim = waiting for USB receiver; solid glowing = connected.

## USB plug-and-play setup (Phase 1: USB only)

1. Run `install.bat` next to `MouseBridge-Receiver.exe` on Windows (copies to `%APPDATA%\MouseBridge`, registers auto-start for your user, configures local-subnet firewall rules for USB tethering, and starts silently in the background).
   - To stop the receiver manually: `MouseBridge-Receiver.exe --stop`
   - To remove everything: run `uninstall.bat`.
2. Install the Android APK (`Mouse`).
3. Plug your phone into Windows via USB using **either**:
   - **USB Debugging + ADB**: the Windows receiver automatically runs `adb reverse tcp:5000 tcp:5000` whenever a USB device is connected (checks beside the exe, `PATH`, and Android SDK path). No Wi-Fi or firewall needed.
   - **USB Tethering**: turn on *USB Tethering* in Android settings. The app discovers Windows directly on the USB RNDIS/NCM interface and ignores Wi-Fi/LAN.

## Build

Windows receiver (MinGW-w64):

```sh
x86_64-w64-mingw32-gcc -O2 -Os -Wall -Wextra -Werror -mwindows -s \
  receiver/main_windows.c \
  -o MouseBridge-Receiver.exe \
  -lws2_32 -liphlpapi -luser32 -ladvapi32 -lkernel32
```

Protocol unit tests:

```sh
gcc -O2 -Wall -Wextra -Werror receiver/protocol_test.c -o /tmp/protocol_test
/tmp/protocol_test
```

Android release APK (JDK 17 and Gradle 8.9):

```sh
gradle --no-daemon assembleRelease
```

## Protocol & roadmap

See [PROTOCOL.md](PROTOCOL.md) for the fixed 7-byte packet format.

- Phase 1 (current): USB only (ADB reverse + USB tethering).
- Planned: Bluetooth HID/RFCOMM and Wi-Fi transport modes.
