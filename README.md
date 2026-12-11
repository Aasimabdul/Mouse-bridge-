# MouseBridge

Turn an Android phone into a wireless touchpad for a Windows PC. The app is designed around a clean touch surface, a tiny theme-cycle dot, and automatic local-network discovery.

## Project status

**Early implementation — not a complete or device-tested release.**

Added on the `phase1/implementation` branch:
- Android Compose touch surface with pointer movement, tap-to-left-click, long-press-to-right-click, two-finger scroll, and a small theme-cycle/connection dot.
- Android sender that discovers a Windows receiver over UDP and streams the shared 7-byte protocol over TCP, with retry after connection loss.
- Windows Go receiver for relative cursor movement, button-state transitions, wheel input, and UDP discovery.
- Windows install/uninstall batch scripts.
- GitHub Actions workflows intended to build the Windows receiver and Android debug APK.
- Protocol documentation.

Still outstanding:
- USB OTG mouse-HID mode.
- Real Android/Windows end-to-end testing and gesture tuning.
- Verified successful CI artifacts, signed APK, and a versioned release.
- Authentication/encryption for network traffic.

## Build

Android debug APK (requires JDK 17 and Gradle 8.9):

```sh
gradle --no-daemon assembleDebug
```

Windows receiver (requires Go 1.22+ on Windows):

```powershell
cd receiver
go build -trimpath -o ../MouseBridge-Receiver.exe .
```

GitHub Actions workflows are configured to upload temporary build artifacts. Those artifacts are not published releases, and build success must be confirmed in the Actions run.

## Network ports

- TCP 5000: fixed-size 7-byte input packets.
- UDP 5001: local-network discovery.

See [PROTOCOL.md](PROTOCOL.md) for the packet layout. Allow these ports only on trusted private networks. The prototype currently has no authentication or encryption; do not expose it to public networks.

## Install scripts

Place `MouseBridge-Receiver.exe` beside `install.bat` and run the installer on Windows. It configures startup and private-network firewall rules; administrator approval may be required. Run `uninstall.bat` to remove those entries.

## License

License not yet specified.
