//! Platform-independent protocol logic (see PROTOCOL.md), unit-tested on any OS.

use std::io::{self, Read, Write};

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::Aes256Gcm;
use hmac::{Hmac, Mac};
use p256::elliptic_curve::sec1::ToEncodedPoint;
use sha2::{Digest, Sha256};

pub const TCP_PORT: u16 = 5000;
pub const UDP_PORT: u16 = 5001;
pub const PACKET_SIZE: usize = 7;
/// Byte 1 of the first Wi-Fi packet: a session from a paired phone, or a request to pair.
pub const WIFI_VERSION: u8 = 3;
pub const PAIR_VERSION: u8 = 5;
/// Wrong codes before pairing pauses and the code changes.
pub const CODE_TRIES: u32 = 5;
pub const SECRET_LEN: usize = 32;
/// An uncompressed P-256 point.
pub const PUBLIC_LEN: usize = 65;
/// Largest plaintext in one encrypted Wi-Fi frame.
pub const MAX_FRAME: usize = 4096;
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

pub struct Pairing {
    pub public: [u8; PUBLIC_LEN],
    pub secret: [u8; SECRET_LEN],
}

/// The PC's half of an ECDH pairing. `None` if the phone's key is not a point on the curve.
pub fn pair(phone: &[u8], device: &[u8; 16], mut random: impl FnMut() -> Option<[u8; 32]>) -> Option<Pairing> {
    let phone = p256::PublicKey::from_sec1_bytes(phone).ok()?;
    // Almost every 32-byte string is a valid private key; try again for the rest.
    let private = (0..8).find_map(|_| p256::SecretKey::from_slice(&random()?).ok())?;
    let shared = p256::ecdh::diffie_hellman(private.to_nonzero_scalar(), phone.as_affine());
    let shared: &[u8] = shared.raw_secret_bytes();
    Some(Pairing {
        public: private.public_key().to_encoded_point(false).as_bytes().try_into().ok()?,
        secret: Sha256::new().chain_update(b"bridge pair").chain_update(shared).chain_update(device).finalize().into(),
    })
}

/// What a phone sends to show it read the 4-digit code off this PC's screen.
/// It is keyed by the ECDH secret, so someone merely listening learns nothing about the code.
pub fn code_proof(secret: &[u8], code: &str) -> [u8; 32] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(secret).expect("any key length");
    mac.update(b"bridge code");
    mac.update(code.as_bytes());
    mac.finalize().into_bytes().into()
}

/// Comparison that does not stop at the first difference.
pub fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0, |diff, (x, y)| diff | (x ^ y)) == 0
}

fn session_cipher(key: &[u8], label: &[u8], client: &[u8; 16], server: &[u8; 16]) -> Aes256Gcm {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("any key length");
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
    pub fn server(inner: S, key: &[u8], client: &[u8; 16], server: &[u8; 16]) -> Self {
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
        session(b"DEMO123456789ABC").read_exact(&mut out).unwrap();
        assert_eq!(&out, b"hello");
        assert!(session(b"DEMO123456789ABD").read_exact(&mut out).is_err());
    }

    #[test]
    fn pairs_and_rejects_bad_keys() {
        let phone = p256::SecretKey::from_slice(&[7; 32]).unwrap();
        let point = phone.public_key().to_encoded_point(false);
        let made = pair(point.as_bytes(), &[9; 16], || Some([5; 32])).unwrap();
        let pc = p256::PublicKey::from_sec1_bytes(&made.public).unwrap();
        let shared = p256::ecdh::diffie_hellman(phone.to_nonzero_scalar(), pc.as_affine());
        let secret: [u8; 32] = Sha256::new()
            .chain_update(b"bridge pair").chain_update(shared.raw_secret_bytes()).chain_update([9; 16])
            .finalize().into();
        assert_eq!(made.secret, secret);
        assert!(pair(&[4; 65], &[9; 16], || Some([5; 32])).is_none());
    }

    #[test]
    fn code_proof_depends_on_the_code_and_the_secret() {
        let proof = code_proof(&[1; 32], "4827");
        assert!(same(&proof, &code_proof(&[1; 32], "4827")));
        assert!(!same(&proof, &code_proof(&[1; 32], "4828")));
        assert!(!same(&proof, &code_proof(&[2; 32], "4827")));
        assert!(!same(&proof, &proof[..31]));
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
