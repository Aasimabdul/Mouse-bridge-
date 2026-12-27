# Bridge transport protocol (v1)

Bridge uses a fixed-size 7-byte packet over every transport. TCP is a byte stream, so receivers always read exactly 7 bytes per packet (`recv_exact` loop).

| Byte | Meaning |
|---|---|
| 0 | Packet type |
| 1 | Button state bitmask for type `2`; `0` for other types |
| 2–3 | Signed 16-bit little-endian horizontal delta (`dx`); key code or character for types `5`/`6` |
| 4–5 | Signed 16-bit little-endian vertical delta (`dy`); modifier mask for type `5` |
| 6 | Signed 8-bit wheel step delta |

Packet types:

- `0` — keepalive / probe ping (no input emitted; allows connection probing and dead-cable detection).
- `1` — relative pointer movement (`dx`, `dy` injected via Windows `SendInput` with `MOUSEEVENTF_MOVE`).
- `2` — complete button state bitmask (bit 0 = left, bit 1 = right, bit 2 = middle). Only state transitions emit down/up events. All held buttons are released on disconnect.
- `3` — vertical wheel delta (`wheel * WHEEL_DELTA`, positive = up, negative = down).
- `4` — horizontal wheel delta (`wheel * WHEEL_DELTA`, reserved for future gestures).
- `5` — key tap: `dx` = Windows virtual-key code, `dy` = modifiers (bit 0 Ctrl, 1 Shift, 2 Alt, 3 Win).
- `6` — text: `dx` = one UTF-16 code unit.
- `7` — Wi-Fi only, first packet: byte 1 = version `2`. Starts the handshake below.
- `8` — hello: the receiver replies `N`, a length byte, then the PC name in UTF-8.
- `9` — clipboard text, `dx` = one UTF-16 code unit.
- `10` — end of clipboard text: the receiver puts it on the clipboard.

## USB discovery and transport

USB peers are trusted:

1. **ADB reverse over USB (preferred plug-and-play when USB Debugging is on)**
   - The Windows receiver watches `WM_DEVICECHANGE` and silently runs `adb.exe reverse tcp:5000 tcp:5000` (if `adb.exe` is beside the EXE, on `PATH`, or in `%LOCALAPPDATA%\Android\Sdk\platform-tools\`).
   - The Android app connects directly to `127.0.0.1:5000` and probes with a 7-byte type `0` ping.
   - Requires no Wi-Fi and no Windows Firewall rules.

2. **USB Tethering (RNDIS / Remote NDIS / NCM / ECM / CDC)**
   - The Android app sends `MOUSEBRIDGE_DISCOVER` over UDP port `5001` to the directed subnet broadcast address of USB tethering interfaces (`rndis*`, `usb*`, `ncm*`, `ecm*`, `cdc*`).
   - The Windows receiver checks the sender IP against loopback and active non-Wi-Fi USB network adapter subnets (`Remote NDIS`, `RNDIS`, `USB`, `NCM`, `ECM`, `CDC`, `Android`), ignoring Wi-Fi and LAN requests.
   - It responds with `MOUSEBRIDGE_HERE:<IPv4>:5000:<PC name>`, and the Android app opens TCP port `5000` to that IP.

## Bluetooth

RFCOMM, service UUID `6b1f8c2a-4d3e-4a57-9c1b-7e2a5d90b4f1`. Authentication and encryption are required, so the phone must be paired.

## Wi-Fi

Off until enabled from the tray icon. Peers must be on a local subnet and hold the 16-character key (80 random bits).

1. Phone sends packet `7` followed by a 16-byte random nonce.
2. PC replies with its own 16-byte random nonce.
3. Both derive `HMAC-SHA256(key, label || phone nonce || PC nonce)` with labels `bridge c2s` and `bridge s2c`.
4. Everything after that is AES-256-GCM frames: `u16` big-endian length, then ciphertext and tag. The nonce is 4 zero bytes plus a big-endian `u64` frame counter per direction.
5. The PC answers the first valid frame with an encrypted `K`; otherwise it closes the connection.

There is no forward secrecy: someone who records traffic and later learns the key can decrypt it.
