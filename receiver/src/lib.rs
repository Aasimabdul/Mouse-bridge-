//! Platform-independent protocol logic (see PROTOCOL.md), unit-tested on any OS.

pub const TCP_PORT: u16 = 5000;
pub const UDP_PORT: u16 = 5001;
pub const PACKET_SIZE: usize = 7;
pub const PIN_LEN: usize = 6;
pub const DISCOVER_REQUEST: &[u8] = b"MOUSEBRIDGE_DISCOVER";
pub const AUTH_OK: u8 = b'K';
pub const NAME_REPLY: u8 = b'N';

pub const PKT_MOVE: u8 = 1;
pub const PKT_BUTTONS: u8 = 2;
pub const PKT_WHEEL: u8 = 3;
pub const PKT_HWHEEL: u8 = 4;
pub const PKT_KEY: u8 = 5;
pub const PKT_CHAR: u8 = 6;
pub const PKT_AUTH: u8 = 7;
pub const PKT_HELLO: u8 = 8;

pub const BUTTON_MASK: u8 = 0b111;

#[derive(Debug, PartialEq, Eq)]
pub struct Packet {
    pub kind: u8,
    pub buttons: u8,
    pub dx: i16,
    pub dy: i16,
    pub wheel: i8,
}

pub fn decode(raw: &[u8; PACKET_SIZE]) -> Packet {
    Packet {
        kind: raw[0],
        buttons: raw[1] & BUTTON_MASK,
        dx: i16::from_le_bytes([raw[2], raw[3]]),
        dy: i16::from_le_bytes([raw[4], raw[5]]),
        wheel: raw[6] as i8,
    }
}

pub fn auth_matches(raw: &[u8; PACKET_SIZE], pin: &[u8; PIN_LEN]) -> bool {
    let diff = raw[1..].iter().zip(pin).fold(0, |acc, (a, b)| acc | (a ^ b));
    raw[0] == PKT_AUTH && diff == 0
}

/// Five wrong PINs lock Wi-Fi; each further lockout doubles, up to one hour.
#[derive(Default)]
pub struct Lockout {
    failures: u32,
    strikes: u32,
    locked_until_ms: u64,
}

impl Lockout {
    pub fn check(&mut self, now_ms: u64, correct: impl FnOnce() -> bool) -> bool {
        if now_ms < self.locked_until_ms {
            return false;
        }
        if correct() {
            *self = Self::default();
            return true;
        }
        self.failures += 1;
        if self.failures >= 5 {
            self.failures = 0;
            self.locked_until_ms = now_ms + (60_000u64 << self.strikes.min(6)).min(3_600_000);
            self.strikes += 1;
        }
        false
    }
}

pub fn is_discover_request(data: &[u8]) -> bool {
    let end = data
        .iter()
        .rposition(|b| !matches!(b, b'\r' | b'\n' | b' ' | b'\t' | 0))
        .map_or(0, |i| i + 1);
    &data[..end] == DISCOVER_REQUEST
}

/// USB tethering adapters. Wired LAN dongles also say "USB", so they are excluded:
/// their peers must never be able to type on this PC without the PIN.
pub fn is_usb_tether_adapter(name: &str) -> bool {
    let name = name.to_ascii_lowercase();
    let has = |words: &[&str]| words.iter().any(|w| name.contains(w));
    !has(&["gbe", "gigabit", "10/100", "fast ethernet"])
        && has(&["rndis", "remote ndis", "usb", "ncm", "ecm", "cdc", "android"])
}

pub fn in_subnet(peer: u32, interface: u32, prefix: u8) -> bool {
    let mask = match prefix {
        0 => return false,
        p if p >= 32 => u32::MAX,
        p => u32::MAX << (32 - p),
    };
    peer & mask == interface & mask
}

/// `NAME_REPLY, length, UTF-8 name`, cut on a character boundary.
pub fn name_reply(name: &str) -> Vec<u8> {
    let mut end = name.len().min(63);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    let mut out = vec![NAME_REPLY, end as u8];
    out.extend_from_slice(&name.as_bytes()[..end]);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_packets() {
        let p = decode(&[PKT_MOVE, 0xFF, 0xF6, 0xFF, 0x10, 0x00, 0xFD]);
        assert_eq!((p.kind, p.buttons, p.dx, p.dy, p.wheel), (1, 7, -10, 16, -3));
    }

    #[test]
    fn pin_and_lockout() {
        let good = [PKT_AUTH, b'1', b'2', b'3', b'4', b'5', b'6'];
        assert!(auth_matches(&good, b"123456"));
        assert!(!auth_matches(&good, b"123457"));
        let mut lock = Lockout::default();
        for _ in 0..5 {
            assert!(!lock.check(0, || false));
        }
        assert!(!lock.check(59_999, || true));
        for _ in 0..5 {
            assert!(!lock.check(60_000, || false));
        }
        assert!(!lock.check(60_000 + 119_999, || true));
        assert!(lock.check(60_000 + 120_000, || true));
    }

    #[test]
    fn discovery_and_adapters() {
        assert!(is_discover_request(b"MOUSEBRIDGE_DISCOVER\r\n"));
        assert!(!is_discover_request(b"MOUSEBRIDGE_DISCOVER_X"));
        assert!(is_usb_tether_adapter("Remote NDIS based Internet Sharing Device"));
        assert!(!is_usb_tether_adapter("Realtek USB GbE Family Controller"));
        assert!(!is_usb_tether_adapter("Intel(R) Wi-Fi 6 AX201"));
        assert!(in_subnet(0xC0A8_2A81, 0xC0A8_2A0A, 24));
        assert!(!in_subnet(0xC0A8_0105, 0xC0A8_2A0A, 24));
    }

    #[test]
    fn names_are_cut_on_char_boundaries() {
        assert_eq!(name_reply("PC"), b"N\x02PC");
        assert_eq!(name_reply(&"é".repeat(40))[1], 62);
    }
}
