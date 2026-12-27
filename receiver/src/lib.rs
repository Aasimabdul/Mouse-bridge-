//! Platform-independent protocol logic (see PROTOCOL.md), unit-tested on any OS.

use std::io::{self, Read, Write};

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::Aes256Gcm;
use hmac::{Hmac, Mac};
use sha2::Sha256;

pub const TCP_PORT: u16 = 5000;
pub const UDP_PORT: u16 = 5001;
pub const PACKET_SIZE: usize = 7;
pub const KEY_LEN: usize = 16;
pub const WIFI_VERSION: u8 = 2;
/// Largest plaintext in one encrypted Wi-Fi frame.
pub const MAX_FRAME: usize = 4096;
/// Crockford base32: no I, L, O or U, so a key is easy to read and type.
const KEY_ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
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
pub const PKT_CLIP: u8 = 9;
pub const PKT_CLIP_END: u8 = 10;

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

/// An 80-bit Wi-Fi key from ten random bytes, as sixteen characters.
pub fn key_from_random(random: [u8; 10]) -> String {
    let bits = random.iter().fold(0u128, |acc, &b| (acc << 8) | b as u128);
    (0..KEY_LEN).rev().map(|i| KEY_ALPHABET[((bits >> (i * 5)) & 31) as usize] as char).collect()
}

/// `XXXX-XXXX-XXXX-XXXX`
pub fn display_key(key: &str) -> String {
    key.as_bytes().chunks(4).map(|c| String::from_utf8_lossy(c)).collect::<Vec<_>>().join("-")
}

fn session_cipher(key: &str, label: &[u8], client: &[u8; 16], server: &[u8; 16]) -> Aes256Gcm {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key.as_bytes()).expect("any key length");
    mac.update(label);
    mac.update(client);
    mac.update(server);
    Aes256Gcm::new_from_slice(&mac.finalize().into_bytes()).expect("32 byte key")
}

fn nonce(counter: u64) -> [u8; 12] {
    let mut out = [0u8; 12];
    out[4..].copy_from_slice(&counter.to_be_bytes());
    out
}

/// AES-256-GCM framing for Wi-Fi: `u16 length, ciphertext+tag`, counter nonces.
pub struct Secure<S> {
    inner: S,
    seal: Aes256Gcm,
    open: Aes256Gcm,
    sent: u64,
    received: u64,
    plain: Vec<u8>,
    used: usize,
}

impl<S: Read + Write> Secure<S> {
    /// The receiver's side of a session; both nonces must be fresh per connection.
    pub fn server(inner: S, key: &str, client: &[u8; 16], server: &[u8; 16]) -> Self {
        Secure {
            inner,
            seal: session_cipher(key, b"bridge s2c", client, server),
            open: session_cipher(key, b"bridge c2s", client, server),
            sent: 0,
            received: 0,
            plain: Vec::new(),
            used: 0,
        }
    }
}

impl<S: Read> Read for Secure<S> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if self.used == self.plain.len() {
            let mut header = [0u8; 2];
            self.inner.read_exact(&mut header)?;
            let len = u16::from_be_bytes(header) as usize;
            if !(17..=MAX_FRAME + 16).contains(&len) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            let mut sealed = vec![0u8; len];
            self.inner.read_exact(&mut sealed)?;
            self.plain = self
                .open
                .decrypt(&nonce(self.received).into(), sealed.as_slice())
                .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
            self.received += 1;
            self.used = 0;
        }
        let n = out.len().min(self.plain.len() - self.used);
        out[..n].copy_from_slice(&self.plain[self.used..self.used + n]);
        self.used += n;
        Ok(n)
    }
}

impl<S: Write> Write for Secure<S> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let part = &data[..data.len().min(MAX_FRAME)];
        let sealed = self
            .seal
            .encrypt(&nonce(self.sent).into(), part)
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
        self.sent += 1;
        let mut frame = (sealed.len() as u16).to_be_bytes().to_vec();
        frame.extend_from_slice(&sealed);
        self.inner.write_all(&frame)?;
        Ok(part.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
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
    fn decrypts_a_frame_made_by_another_implementation() {
        let frame: Vec<u8> = vec![0, 21, 104, 158, 154, 170, 123, 80, 186, 67, 8, 156, 173, 228, 78, 63, 235, 174, 253, 140, 252, 61, 177];
        let session = |key| Secure::server(io::Cursor::new(frame.clone()), key, &[1; 16], &[2; 16]);
        let mut out = [0u8; 5];
        session("DEMO123456789ABC").read_exact(&mut out).unwrap();
        assert_eq!(&out, b"hello");
        assert!(session("DEMO123456789ABD").read_exact(&mut out).is_err());
    }

    #[test]
    fn keys_are_readable() {
        assert_eq!(key_from_random([0; 10]), "0000000000000000");
        assert_eq!(key_from_random([255; 10]), "ZZZZZZZZZZZZZZZZ");
        assert_eq!(display_key("ABCDEFGH12345678"), "ABCD-EFGH-1234-5678");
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
