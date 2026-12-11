# MouseBridge transport protocol (v1)

MouseBridge uses the same fixed-size 7-byte packet over every transport. TCP is a byte stream, so receivers must read exactly 7 bytes per packet; a single network read is not guaranteed to return one complete packet.

| Byte | Meaning |
|---|---|
| 0 | Packet type |
| 1 | Button state for type 2; reserved and set to 0 for types 1 and 3 |
| 2–3 | Signed 16-bit little-endian horizontal delta |
| 4–5 | Signed 16-bit little-endian vertical delta |
| 6 | Signed 8-bit wheel delta |

Packet types:

- `1` — relative pointer movement. `dx` and `dy` are signed pixel-like deltas. Button byte and wheel byte are ignored.
- `2` — complete button state, not a click event. Bit 0 = left, bit 1 = right, bit 2 = middle. All other bits must be zero. A held button remains held until its bit clears in a later packet.
- `3` — wheel movement. Byte 6 is a signed step count; positive means up and negative means down. The Windows receiver maps each step to 120 wheel units.

Discovery over UDP port 5001:

1. Sender broadcasts the ASCII text `MOUSEBRIDGE_DISCOVER`.
2. Receiver responds to that sender with `MOUSEBRIDGE_HERE:<IPv4>:5000`.
3. Sender opens TCP port 5000 at the returned address and streams 7-byte packets.

The receiver currently implements TCP mouse input and UDP discovery. Android sender, USB HID mode, and other transports are not yet implemented. Do not treat this scaffold as a complete end-user release.
