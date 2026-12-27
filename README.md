# Mouse

A minimal, low-latency Android touchpad with an invisible, sub-2 MB Windows USB receiver — designed for a plug-and-play experience over USB first (Bluetooth and Wi-Fi too).

## Size & resource targets

- **Windows receiver (`MouseBridge-Receiver.exe`)**: pure Win32 C, **under 2 MB** (~57 KB), no console window, low RAM (~1–2 MB), zero external runtime dependencies.
- **Android app (`Mouse`)**: native Android `View`, **under 3 MB** (~20–25 KB).

## Touch controls

- **One finger move**: move pointer (sub-pixel smoothing enabled).
- **Tap**: left-click.
- **Double-tap & hold/move**: left-button drag-and-drop.
- **Long-press**: right-click (with subtle haptic pulse).
- **Two-finger tap**: right-click.
- **Two-finger move**: vertical or horizontal scroll.
- **Three-finger tap**: middle-click.
- **Keyboard icon (top left)**: opens the keyboard.
- **Corner dot**: cycles color theme on tap. Hollow/dim = waiting for USB receiver; solid glowing = connected.

## Bluetooth and Wi-Fi

Tap the label at the top of the app to choose USB, Wi-Fi or Bluetooth.

- **Bluetooth**: pair the phone and PC in their settings, then pick the PC in the app.
- **Wi-Fi**: click the tray icon on the PC, tick **Allow Wi-Fi**, and enter the PIN in the app. Run `install.bat` as Administrator once for the firewall rules. Wi-Fi typing is not encrypted: use only trusted networks, never public Wi-Fi.

## Keyboard

Tap the keyboard icon to type on the PC with your phone's own keyboard. The extra panel adds Esc, Tab, Ctrl, Alt, Shift, Win, arrows, Home/End, PgUp/PgDn, Delete, F1–F12 and common shortcuts (Copy, Paste, Undo, Alt+Tab, Desktop, Lock). Ctrl/Alt/Shift/Win apply to the next key only. Back closes the keyboard.

Keyboard support needs the app **and** the Windows receiver from the same version. Windows does not let the receiver type into apps running as Administrator, and Ctrl+Alt+Del cannot be sent.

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
x86_64-w64-mingw32-windres -I receiver receiver/app.rc -O coff -o app.res
x86_64-w64-mingw32-gcc -O2 -Os -Wall -Wextra -Werror -mwindows -s \
  receiver/main_windows.c app.res \
  -o MouseBridge-Receiver.exe \
  -lws2_32 -liphlpapi -luser32 -ladvapi32 -lshell32 -lkernel32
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

- USB (ADB reverse or tethering), Bluetooth RFCOMM, and PIN-protected Wi-Fi.
