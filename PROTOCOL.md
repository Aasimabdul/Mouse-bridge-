# MouseBridge transport protocol (v1)

MouseBridge uses a fixed-size 7-byte packet over every transport. TCP is a byte stream, so receivers always read exactly 7 bytes per packet (`recv_exact` loop).

| Byte | Meaning |
|---|---|
| 0 | Packet type |
| 1 | Button state bitmask for type `2`; `0` for other types |
| 2–3 | Signed 16-bit little-endian horizontal delta (`dx`) |
| 4–5 | Signed 16-bit little-endian vertical delta (`dy`) |
| 6 | Signed 8-bit wheel step delta |

Packet types:

- `0` — keepalive / probe ping (no input emitted; allows connection probing and dead-cable detection).
- `1` — relative pointer movement (`dx`, `dy` injected via Windows `SendInput` with `MOUSEEVENTF_MOVE`).
- `2` — complete button state bitmask (bit 0 = left, bit 1 = right, bit 2 = middle). Only state transitions emit down/up events. All held buttons are released on disconnect.
- `3` — vertical wheel delta (`wheel * WHEEL_DELTA`, positive = up, negative = down).
- `4` — horizontal wheel delta (`wheel * WHEEL_DELTA`, reserved for future gestures).

## USB discovery and transport

Current scope is **USB only** (Wi-Fi and Bluetooth are deferred to later releases):

1. **ADB reverse over USB (preferred plug-and-play when USB Debugging is on)**
   - The Windows receiver watches `WM_DEVICECHANGE` and silently runs `adb.exe reverse tcp:5000 tcp:5000` (if `adb.exe` is beside the EXE, on `PATH`, or in `%LOCALAPPDATA%\Android\Sdk\platform-tools\`).
   - The Android app connects directly to `127.0.0.1:5000` and probes with a 7-byte type `0` ping.
   - Requires no Wi-Fi and no Windows Firewall rules.

2. **USB Tethering (RNDIS / Remote NDIS / NCM / ECM / CDC)**
   - The Android app sends `MOUSEBRIDGE_DISCOVER` over UDP port `5001` to the directed subnet broadcast address of USB tethering interfaces (`rndis*`, `usb*`, `ncm*`, `ecm*`, `cdc*`).
   - The Windows receiver checks the sender IP against loopback and active non-Wi-Fi USB network adapter subnets (`Remote NDIS`, `RNDIS`, `USB`, `NCM`, `ECM`, `CDC`, `Android`), ignoring Wi-Fi and LAN requests.
   - It responds with `MOUSEBRIDGE_HERE:<USB_IPv4>:5000`, and the Android app opens TCP port `5000` to that IP.
