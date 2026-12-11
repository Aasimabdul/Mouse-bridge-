# MouseBridge

Turn an Android phone into a wireless touchpad for a Windows PC. The goal is a clean, low-friction mouse surface with automatic local-network discovery and no on-screen buttons cluttering the pad.

## Project status

**Early implementation — not a complete release.**

Implemented in the `phase1/implementation` branch:
- Windows Go receiver source for relative cursor movement, button-state transitions, and wheel input.
- UDP discovery responder on port 5001 and TCP packet receiver on port 5000.
- Windows install/uninstall batch scripts.
- GitHub Actions workflow to compile and upload a Windows receiver artifact.

Not implemented or not yet verified:
- Android app / installable APK and touchpad UI.
- Automatic reconnect and gesture handling in the Android sender.
- USB OTG mouse-HID mode.
- End-to-end pairing and real-device tests.
- A signed, versioned release.

## Build the Windows receiver

Install Go, then from the `receiver` directory run:

```powershell
go build -o MouseBridge-Receiver.exe .
```

The GitHub Actions workflow also builds the executable and uploads it as a temporary workflow artifact when triggered. A workflow artifact is not a published release.

## Network ports

- TCP 5000: fixed-size 7-byte input packets.
- UDP 5001: local-network discovery.

See [PROTOCOL.md](PROTOCOL.md) for the packet layout. Allow these ports only on trusted private networks. The current prototype has no authentication or encryption, so do not expose it to public networks.

## Install scripts

Run `install.bat` on the Windows PC to configure startup and a Windows Firewall rule. Administrator approval may be required. Run `uninstall.bat` to remove those entries.

## License

License not yet specified.
