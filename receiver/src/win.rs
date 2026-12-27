use std::io::{self, Read, Write};
use std::mem::{size_of, zeroed};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use bridge_receiver::*;
use windows_sys::core::GUID;
use windows_sys::Win32::Devices::Bluetooth::*;
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::NetworkManagement::IpHelper::*;
use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
use windows_sys::Win32::Networking::WinSock::*;
use windows_sys::Win32::Security::Cryptography::*;
use windows_sys::Win32::System::DataExchange::*;
use windows_sys::Win32::System::Memory::*;
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::System::Registry::*;
use windows_sys::Win32::System::Shutdown::LockWorkStation;
use windows_sys::Win32::System::SystemInformation::*;
use windows_sys::Win32::System::Threading::*;
use windows_sys::Win32::UI::Input::KeyboardAndMouse::*;
use windows_sys::Win32::UI::Shell::*;
use windows_sys::Win32::UI::WindowsAndMessaging::*;

/// Same UUID as BT_SERVICE in the Android app.
const BT_SERVICE: GUID = GUID::from_u128(0x6b1f8c2a_4d3e_4a57_9c1b_7e2a5d90b4f1);
const WM_TRAY: u32 = WM_APP + 1;
const MENU_WIFI: usize = 1;
const MENU_EXIT: usize = 2;
const MENU_FORGET: usize = 3;
const STACK: usize = 64 * 1024;
/// Wi-Fi log-in does elliptic-curve maths and may show a dialog.
const PAIR_STACK: usize = 512 * 1024;
const CREATE_NO_WINDOW_FLAG: u32 = 0x0800_0000;
const REG_KEY: &str = "Software\\Bridge";
const DEVICES_KEY: &str = "Software\\Bridge\\Devices";
/// How long a "No" keeps further pairing requests quiet.
const DENIED_QUIET: Duration = Duration::from_secs(30);

type Kick = Box<dyn FnOnce() + Send>;

/// The one phone currently in control.
struct Active {
    id: usize,
    kick: Option<Kick>,
    held: u8,
    high_surrogate: u16,
}

static ACTIVE: Mutex<Active> = Mutex::new(Active { id: 0, kick: None, held: 0, high_surrogate: 0 });
static NEXT_ID: AtomicUsize = AtomicUsize::new(1);
static PENDING_AUTH: AtomicUsize = AtomicUsize::new(0);
static WIFI: AtomicBool = AtomicBool::new(false);
static PAIRING: AtomicBool = AtomicBool::new(false);
static DENIED: Mutex<Option<Instant>> = Mutex::new(None);
static ADB_WAKE: OnceLock<Sender<()>> = OnceLock::new();
static TASKBAR_CREATED: OnceLock<u32> = OnceLock::new();

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(Some(0)).collect()
}

fn pc_name() -> String {
    let mut buf = [0u16; 128];
    let mut len = buf.len() as u32;
    if unsafe { GetComputerNameExW(ComputerNamePhysicalDnsHostname, buf.as_mut_ptr(), &mut len) } == 0 {
        return "Windows PC".into();
    }
    String::from_utf16_lossy(&buf[..len as usize])
}

// ---------- input injection ----------

fn send(inputs: &[INPUT]) {
    if !inputs.is_empty() {
        unsafe { SendInput(inputs.len() as u32, inputs.as_ptr(), size_of::<INPUT>() as i32) };
    }
}

fn mouse(flags: MOUSE_EVENT_FLAGS, dx: i32, dy: i32, data: i32) {
    let mut input: INPUT = unsafe { zeroed() };
    input.r#type = INPUT_MOUSE;
    input.Anonymous.mi = MOUSEINPUT { dx, dy, mouseData: data as _, dwFlags: flags, time: 0, dwExtraInfo: 0 };
    send(&[input]);
}

fn keyboard(vk: u16, scan: u16, flags: KEYBD_EVENT_FLAGS) -> INPUT {
    let mut input: INPUT = unsafe { zeroed() };
    input.r#type = INPUT_KEYBOARD;
    input.Anonymous.ki = KEYBDINPUT { wVk: vk, wScan: scan, dwFlags: flags, time: 0, dwExtraInfo: 0 };
    input
}

fn virtual_key(vk: u16, up: bool) -> INPUT {
    let mut flags = if up { KEYEVENTF_KEYUP } else { 0 };
    // Navigation and Windows keys are "extended", otherwise they act like numpad keys.
    if (VK_PRIOR..=VK_DOWN).contains(&vk) || vk == VK_INSERT || vk == VK_DELETE || vk == VK_LWIN
        || (VK_VOLUME_MUTE..=VK_MEDIA_PLAY_PAUSE).contains(&vk)
    {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    let scan = unsafe { MapVirtualKeyW(vk as u32, MAPVK_VK_TO_VSC) } as u16;
    keyboard(vk, scan, flags)
}

/// Modifiers down, key, modifiers up in one call, so nothing can stay stuck.
fn key_tap(vk: u16, modifiers: u16) {
    if vk == 0 || vk > 0xFE {
        return;
    }
    // Windows ignores an injected Win+L, so lock directly.
    if vk == b'L' as u16 && modifiers == 8 {
        unsafe { LockWorkStation() };
        return;
    }
    let held: Vec<u16> = [(1, VK_CONTROL), (2, VK_SHIFT), (4, VK_MENU), (8, VK_LWIN)]
        .iter()
        .filter(|(bit, _)| modifiers & bit != 0)
        .map(|&(_, key)| key)
        .collect();
    let mut inputs: Vec<INPUT> = held.iter().map(|&k| virtual_key(k, false)).collect();
    inputs.push(virtual_key(vk, false));
    inputs.push(virtual_key(vk, true));
    inputs.extend(held.iter().rev().map(|&k| virtual_key(k, true)));
    send(&inputs);
}

fn type_unit(active: &mut Active, unit: u16) {
    if (0xD800..0xDC00).contains(&unit) {
        active.high_surrogate = unit; // first half of an emoji
        return;
    }
    let mut units = Vec::with_capacity(2);
    if (0xDC00..0xE000).contains(&unit) {
        if active.high_surrogate == 0 {
            return;
        }
        units.push(active.high_surrogate);
    }
    units.push(unit);
    active.high_surrogate = 0;
    let inputs: Vec<INPUT> = units
        .iter()
        .flat_map(|&u| {
            [keyboard(0, u, KEYEVENTF_UNICODE), keyboard(0, u, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP)]
        })
        .collect();
    send(&inputs);
}

fn set_buttons(active: &mut Active, next: u8) {
    let changed = active.held ^ next;
    let map = [
        (1, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
        (2, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        (4, MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
    ];
    for (bit, down, up) in map {
        if changed & bit != 0 {
            mouse(if next & bit != 0 { down } else { up }, 0, 0, 0);
        }
    }
    active.held = next;
}

fn dispatch(id: usize, packet: &Packet) {
    let mut active = ACTIVE.lock().unwrap();
    if active.id != id {
        return;
    }
    match packet.kind {
        PKT_MOVE => mouse(MOUSEEVENTF_MOVE, packet.dx.into(), packet.dy.into(), 0),
        PKT_BUTTONS => set_buttons(&mut active, packet.buttons),
        PKT_WHEEL => mouse(MOUSEEVENTF_WHEEL, 0, 0, packet.wheel as i32 * 120),
        PKT_HWHEEL => mouse(MOUSEEVENTF_HWHEEL, 0, 0, packet.wheel as i32 * 120),
        PKT_KEY => key_tap(packet.dx as u16, packet.dy as u16),
        PKT_CHAR if packet.dx != 0 => type_unit(&mut active, packet.dx as u16),
        _ => {}
    }
}

/// Puts text from the phone on the Windows clipboard.
fn set_clipboard(text: &[u16]) {
    let mut units = Vec::with_capacity(text.len() + 1);
    for &unit in text {
        if unit == u16::from(b'\n') {
            units.push(u16::from(b'\r'));
        }
        units.push(unit);
    }
    units.push(0);
    unsafe {
        if OpenClipboard(null_mut()) == 0 {
            return;
        }
        EmptyClipboard();
        let memory = GlobalAlloc(GMEM_MOVEABLE, units.len() * 2);
        if !memory.is_null() {
            let target = GlobalLock(memory) as *mut u16;
            if !target.is_null() {
                std::ptr::copy_nonoverlapping(units.as_ptr(), target, units.len());
                GlobalUnlock(memory);
                SetClipboardData(13 /* CF_UNICODETEXT */, memory as _);
            }
        }
        CloseClipboard();
    }
}

/// Makes this connection the active one and runs it until it closes.
fn serve(mut link: impl Read + Write, kick: Kick) {
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let previous = {
        let mut active = ACTIVE.lock().unwrap();
        set_buttons(&mut active, 0);
        active.id = id;
        active.high_surrogate = 0;
        active.kick.replace(kick)
    };
    if let Some(previous) = previous {
        previous();
    }
    let mut raw = [0u8; PACKET_SIZE];
    let mut clip = Vec::new();
    while link.read_exact(&mut raw).is_ok() {
        match raw[0] {
            PKT_HELLO => {
                if link.write_all(&name_reply(&pc_name())).is_err() {
                    break;
                }
            }
            PKT_CLIP if clip.len() < 100_000 => clip.push(decode(&raw).dx as u16),
            PKT_CLIP_END => {
                if ACTIVE.lock().unwrap().id == id {
                    set_clipboard(&clip);
                }
                clip.clear();
            }
            _ => dispatch(id, &decode(&raw)),
        }
    }
    let mut active = ACTIVE.lock().unwrap();
    if active.id == id {
        set_buttons(&mut active, 0);
        active.id = 0;
        active.kick = None; // before the socket closes, so no stale handle is kicked
    }
}

fn disconnect_active() {
    let kick = ACTIVE.lock().unwrap().kick.take();
    if let Some(kick) = kick {
        kick();
    }
}

// ---------- who may connect ----------

#[derive(PartialEq)]
enum Peer {
    Trusted,
    NeedsPairing,
    Rejected,
}

/// (address, prefix length, is USB tethering) of every adapter that is up.
fn interfaces() -> Vec<(u32, u8, bool)> {
    let mut found = Vec::new();
    let mut len = 16 * 1024u32;
    let flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    for _ in 0..3 {
        let mut buf = vec![0u64; len as usize / 8 + 1];
        let first = buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH;
        let status = unsafe { GetAdaptersAddresses(AF_INET as u32, flags, null(), first, &mut len) };
        if status == ERROR_BUFFER_OVERFLOW {
            continue;
        }
        if status != 0 {
            break;
        }
        let mut next = first;
        while !next.is_null() {
            let adapter = unsafe { &*next };
            next = adapter.Next;
            // 24 = software loopback, 71 = Wi-Fi
            if adapter.OperStatus != IfOperStatusUp || adapter.IfType == 24 {
                continue;
            }
            let usb = adapter.IfType != 71
                && [adapter.Description, adapter.FriendlyName]
                    .iter()
                    .any(|&p| is_usb_tether_adapter(&unsafe { from_wide_ptr(p) }));
            let mut unicast = adapter.FirstUnicastAddress;
            while !unicast.is_null() {
                let entry = unsafe { &*unicast };
                unicast = entry.Next;
                let address = entry.Address.lpSockaddr as *const SOCKADDR_IN;
                if address.is_null() || unsafe { (*address).sin_family } != AF_INET {
                    continue;
                }
                let ip = u32::from_be(unsafe { (*address).sin_addr.S_un.S_addr });
                found.push((ip, entry.OnLinkPrefixLength, usb));
            }
        }
        break;
    }
    found
}

unsafe fn from_wide_ptr(pointer: *const u16) -> String {
    if pointer.is_null() {
        return String::new();
    }
    let mut len = 0;
    while *pointer.add(len) != 0 {
        len += 1;
    }
    String::from_utf16_lossy(std::slice::from_raw_parts(pointer, len))
}

/// Loopback and USB peers are trusted; other local-subnet peers only with Wi-Fi on.
fn classify(peer: IpAddr) -> (Peer, String) {
    let IpAddr::V4(peer) = peer else { return (Peer::Rejected, String::new()) };
    if peer.is_loopback() {
        return (Peer::Trusted, "127.0.0.1".into());
    }
    let mut all = interfaces();
    all.sort_by_key(|i| !i.2); // USB first
    for (ip, prefix, usb) in all {
        if in_subnet(u32::from(peer), ip, prefix) && (usb || WIFI.load(Ordering::Relaxed)) {
            let kind = if usb { Peer::Trusted } else { Peer::NeedsPairing };
            return (kind, std::net::Ipv4Addr::from(ip).to_string());
        }
    }
    (Peer::Rejected, String::new())
}

fn serve_tcp(stream: TcpStream) {
    let _ = stream.set_nodelay(true);
    let Ok(other) = stream.try_clone() else { return };
    serve(stream, Box::new(move || drop(other.shutdown(std::net::Shutdown::Both))));
}

fn random<const N: usize>() -> Option<[u8; N]> {
    let mut out = [0u8; N];
    let status = unsafe {
        BCryptGenRandom(null_mut(), out.as_mut_ptr(), N as u32, BCRYPT_USE_SYSTEM_PREFERRED_RNG)
    };
    (status == 0).then_some(out)
}

/// Runs before the peer may replace the active phone or inject anything:
/// only a paired phone can produce a frame that decrypts.
fn authenticate(mut stream: &TcpStream) -> Option<Secure<TcpStream>> {
    stream.set_read_timeout(Some(Duration::from_secs(3))).ok()?;
    let mut hello = [0u8; PACKET_SIZE];
    let mut device = [0u8; 16];
    stream.read_exact(&mut hello).ok()?;
    if hello[0] != PKT_AUTH {
        return None;
    }
    stream.read_exact(&mut device).ok()?;
    if hello[1] == PAIR_VERSION {
        offer_pairing(stream, &device);
        return None; // the phone reconnects with its new secret
    }
    if hello[1] != WIFI_VERSION {
        return None;
    }
    let mut client = [0u8; 16];
    stream.read_exact(&mut client).ok()?;
    let Some(secret) = load_secret(&device) else {
        let _ = stream.write_all(b"U"); // unknown phone: it should pair
        return None;
    };
    let server = random::<16>()?;
    stream.write_all(b"P").ok()?;
    stream.write_all(&server).ok()?;
    let mut secure = Secure::server(stream.try_clone().ok()?, &secret, &client, &server);
    let mut first = [0u8; PACKET_SIZE];
    secure.read_exact(&mut first).ok()?;
    secure.write_all(&[AUTH_OK]).ok()?;
    stream.set_read_timeout(None).ok()?;
    Some(secure)
}

/// Asks the person at this PC whether the phone may control it.
fn offer_pairing(mut stream: &TcpStream, device: &[u8; 16]) {
    let mut public = [0u8; PUBLIC_LEN];
    let mut length = [0u8; 1];
    if stream.read_exact(&mut public).is_err() || stream.read_exact(&mut length).is_err() {
        return;
    }
    let mut name = vec![0u8; usize::from(length[0].min(64))];
    if stream.read_exact(&mut name).is_err() {
        return;
    }
    let Some(pairing) = pair(&public, device, random::<32>) else { return };
    let quiet = DENIED.lock().unwrap().is_some_and(|at| at.elapsed() < DENIED_QUIET);
    // One question at a time, so nobody can bury the screen in dialogs.
    if quiet || PAIRING.swap(true, Ordering::SeqCst) {
        let _ = stream.write_all(b"X");
        return;
    }
    let name: String = String::from_utf8_lossy(&name).chars().filter(|c| !c.is_control()).collect();
    let text = wide(&format!(
        "Allow \"{name}\" to control this PC's mouse and keyboard?\n\nClick Yes only if you just tapped this PC on your phone."
    ));
    // "No" is the default button, so a stray Enter does not let anyone in.
    let style = MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2 | MB_TOPMOST | MB_SETFOREGROUND;
    let yes = unsafe { MessageBoxW(null_mut(), text.as_ptr(), wide("Bridge").as_ptr(), style) } == IDYES;
    if yes && WIFI.load(Ordering::Relaxed) {
        save_secret(device, &pairing.secret);
        let _ = stream.write_all(b"Y");
        let _ = stream.write_all(&pairing.public);
    } else {
        *DENIED.lock().unwrap() = Some(Instant::now());
        let _ = stream.write_all(b"X");
    }
    PAIRING.store(false, Ordering::SeqCst);
}

fn spawn(work: impl FnOnce() + Send + 'static) {
    spawn_sized(STACK, work);
}

fn spawn_sized(stack: usize, work: impl FnOnce() + Send + 'static) {
    let _ = thread::Builder::new().stack_size(stack).spawn(work);
}

fn tcp_server(listener: TcpListener) {
    for stream in listener.incoming().flatten() {
        let Ok(SocketAddr::V4(peer)) = stream.peer_addr() else { continue };
        match classify(IpAddr::V4(*peer.ip())).0 {
            Peer::Trusted => spawn(move || serve_tcp(stream)),
            Peer::NeedsPairing => {
                if PENDING_AUTH.fetch_add(1, Ordering::SeqCst) >= 4 {
                    PENDING_AUTH.fetch_sub(1, Ordering::SeqCst);
                    continue;
                }
                spawn_sized(PAIR_STACK, move || {
                    let secure = authenticate(&stream);
                    PENDING_AUTH.fetch_sub(1, Ordering::SeqCst);
                    let _ = stream.set_nodelay(true);
                    if let Some(secure) = secure {
                        serve(secure, Box::new(move || drop(stream.shutdown(std::net::Shutdown::Both))));
                    }
                });
            }
            Peer::Rejected => {}
        }
    }
}

fn udp_discovery() {
    let Ok(socket) = UdpSocket::bind(("0.0.0.0", UDP_PORT)) else { return };
    let mut buf = [0u8; 128];
    loop {
        let Ok((len, from)) = socket.recv_from(&mut buf) else {
            thread::sleep(Duration::from_millis(200));
            continue;
        };
        if !is_discover_request(&buf[..len]) {
            continue;
        }
        let (kind, ip) = classify(from.ip());
        if kind != Peer::Rejected {
            let reply = format!("MOUSEBRIDGE_HERE:{ip}:{TCP_PORT}:{}", pc_name());
            let _ = socket.send_to(reply.as_bytes(), from);
        }
    }
}

// ---------- Bluetooth ----------

struct BtSocket(SOCKET);

impl Read for BtSocket {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = unsafe { recv(self.0, buf.as_mut_ptr(), buf.len() as i32, 0) };
        usize::try_from(n).map_err(|_| io::Error::last_os_error())
    }
}

impl Write for BtSocket {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let n = unsafe { winsock_send(self.0, buf.as_ptr(), buf.len() as i32, 0) };
        usize::try_from(n).map_err(|_| io::Error::last_os_error())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

use windows_sys::Win32::Networking::WinSock::send as winsock_send;

impl Drop for BtSocket {
    fn drop(&mut self) {
        unsafe { closesocket(self.0) };
    }
}

/// Listens until accept fails; returns early if there is no usable adapter.
unsafe fn bluetooth_listen() {
    let listener = BtSocket(socket(AF_BTH as i32, SOCK_STREAM, BTHPROTO_RFCOMM as i32));
    if listener.0 == INVALID_SOCKET {
        return;
    }
    let on: u32 = 1;
    // Only paired devices, over an encrypted link.
    for option in [SO_BTH_AUTHENTICATE, SO_BTH_ENCRYPT] {
        let value = &on as *const u32 as *const u8;
        if setsockopt(listener.0, SOL_RFCOMM as i32, option as i32, value, 4) != 0 {
            return;
        }
    }
    let mut address: SOCKADDR_BTH = zeroed();
    address.addressFamily = AF_BTH;
    address.port = u32::MAX; // BT_PORT_ANY
    let raw = &mut address as *mut SOCKADDR_BTH as *mut SOCKADDR;
    let mut len = size_of::<SOCKADDR_BTH>() as i32;
    if bind(listener.0, raw, len) != 0 || getsockname(listener.0, raw, &mut len) != 0 || listen(listener.0, 2) != 0 {
        return;
    }

    let mut id = BT_SERVICE;
    let mut name = wide("Bridge");
    let mut info: CSADDR_INFO = zeroed();
    info.LocalAddr.lpSockaddr = raw;
    info.LocalAddr.iSockaddrLength = len;
    info.iSocketType = SOCK_STREAM;
    info.iProtocol = BTHPROTO_RFCOMM as i32;
    let mut service: WSAQUERYSETW = zeroed();
    service.dwSize = size_of::<WSAQUERYSETW>() as u32;
    service.lpszServiceInstanceName = name.as_mut_ptr();
    service.lpServiceClassId = &mut id;
    service.dwNameSpace = NS_BTH;
    service.dwNumberOfCsAddrs = 1;
    service.lpcsaBuffer = &mut info;
    if WSASetServiceW(&service, RNRSERVICE_REGISTER, 0) != 0 {
        return;
    }
    loop {
        let client = accept(listener.0, null_mut(), null_mut());
        if client == INVALID_SOCKET {
            break;
        }
        spawn(move || {
            serve(BtSocket(client), Box::new(move || unsafe { drop(shutdown(client, SD_BOTH)) }))
        });
    }
    WSASetServiceW(&service, RNRSERVICE_DELETE, 0);
}

fn bluetooth_server() {
    loop {
        unsafe { bluetooth_listen() };
        thread::sleep(Duration::from_secs(10)); // no adapter or Bluetooth off: retry
    }
}

// ---------- ADB reverse ----------

fn find_adb() -> Option<std::path::PathBuf> {
    let beside = std::env::current_exe().ok().and_then(|p| p.parent().map(|d| d.join("adb.exe")));
    let on_path = std::env::var_os("PATH")
        .into_iter()
        .flat_map(|p| std::env::split_paths(&p).collect::<Vec<_>>())
        .map(|d| d.join("adb.exe"));
    let sdk = std::env::var_os("LOCALAPPDATA")
        .map(|d| std::path::PathBuf::from(d).join("Android\\Sdk\\platform-tools\\adb.exe"));
    beside.into_iter().chain(on_path).chain(sdk).find(|p| p.is_file())
}

/// Runs `adb reverse` at start-up and after each USB device change.
fn adb_watcher(changes: Receiver<()>) {
    loop {
        if let Some(adb) = find_adb() {
            let child = Command::new(adb)
                .args(["reverse", "tcp:5000", "tcp:5000"])
                .creation_flags(CREATE_NO_WINDOW_FLAG)
                .spawn();
            if let Ok(mut child) = child {
                let start = Instant::now();
                while matches!(child.try_wait(), Ok(None)) {
                    if start.elapsed() > Duration::from_secs(4) {
                        let _ = child.kill();
                        let _ = child.wait();
                        break;
                    }
                    thread::sleep(Duration::from_millis(100));
                }
            }
        }
        if changes.recv().is_err() {
            return;
        }
        thread::sleep(Duration::from_millis(1200)); // debounce
        while changes.try_recv().is_ok() {}
    }
}

// ---------- settings ----------

fn reg_get(name: &str) -> Option<u32> {
    let (key, name) = (wide(REG_KEY), wide(name));
    let mut value = 0u32;
    let mut size = 4u32;
    let status = unsafe {
        RegGetValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), RRF_RT_REG_DWORD, null_mut(),
            &mut value as *mut u32 as *mut _, &mut size)
    };
    (status == 0).then_some(value)
}

fn reg_set(name: &str, value: u32) {
    let (key, name) = (wide(REG_KEY), wide(name));
    unsafe {
        RegSetKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), REG_DWORD,
            &value as *const u32 as *const _, 4);
    }
}

fn device_value(device: &[u8; 16]) -> Vec<u16> {
    wide(&device.iter().map(|b| format!("{b:02x}")).collect::<String>())
}

fn load_secret(device: &[u8; 16]) -> Option<[u8; SECRET_LEN]> {
    let (key, name) = (wide(DEVICES_KEY), device_value(device));
    let mut secret = [0u8; SECRET_LEN];
    let mut size = SECRET_LEN as u32;
    let status = unsafe {
        RegGetValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), RRF_RT_REG_BINARY, null_mut(),
            secret.as_mut_ptr() as *mut _, &mut size)
    };
    (status == 0 && size as usize == SECRET_LEN).then_some(secret)
}

fn save_secret(device: &[u8; 16], secret: &[u8; SECRET_LEN]) {
    let (key, name) = (wide(DEVICES_KEY), device_value(device));
    unsafe {
        RegSetKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr(), REG_BINARY,
            secret.as_ptr() as *const _, SECRET_LEN as u32);
    }
}

fn forget_phones() {
    unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, wide(DEVICES_KEY).as_ptr()) };
    disconnect_active();
}

/// Wi-Fi is on unless it was switched off from the tray; pairing guards it.
fn load_settings() {
    WIFI.store(reg_get("WiFi") != Some(0), Ordering::Relaxed);
}

fn set_wifi(on: bool) {
    WIFI.store(on, Ordering::Relaxed);
    reg_set("WiFi", on.into());
    if !on {
        disconnect_active();
    }
}

// ---------- tray ----------

unsafe fn tray(window: HWND, action: NOTIFY_ICON_MESSAGE) {
    let mut data: NOTIFYICONDATAW = zeroed();
    data.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
    data.hWnd = window;
    data.uID = 1;
    data.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    data.uCallbackMessage = WM_TRAY;
    data.hIcon = LoadIconW(GetModuleHandleW(null()), 1 as *const u16);
    for (slot, unit) in data.szTip.iter_mut().zip("Bridge".encode_utf16()) {
        *slot = unit;
    }
    Shell_NotifyIconW(action, &data);
}

unsafe fn menu(window: HWND) {
    let menu = CreatePopupMenu();
    if menu.is_null() {
        return;
    }
    let wifi = WIFI.load(Ordering::Relaxed);
    let title = wide(&format!("Bridge on {}", pc_name()));
    let allow = wide("Allow Wi-Fi");
    let forget = wide("Forget paired phones");
    let exit = wide("Exit");
    AppendMenuW(menu, MF_STRING | MF_GRAYED, 0, title.as_ptr());
    AppendMenuW(menu, MF_SEPARATOR, 0, null());
    AppendMenuW(menu, MF_STRING | if wifi { MF_CHECKED } else { 0 }, MENU_WIFI, allow.as_ptr());
    AppendMenuW(menu, MF_STRING, MENU_FORGET, forget.as_ptr());
    AppendMenuW(menu, MF_SEPARATOR, 0, null());
    AppendMenuW(menu, MF_STRING, MENU_EXIT, exit.as_ptr());

    let mut at = POINT { x: 0, y: 0 };
    GetCursorPos(&mut at);
    SetForegroundWindow(window);
    let choice = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, at.x, at.y, 0, window, null());
    DestroyMenu(menu);
    match choice as usize {
        MENU_WIFI => set_wifi(!wifi),
        MENU_FORGET => forget_phones(),
        MENU_EXIT => PostQuitMessage(0),
        _ => {}
    }
}

unsafe extern "system" fn window_proc(window: HWND, message: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if Some(&message) == TASKBAR_CREATED.get() {
        tray(window, NIM_ADD); // Explorer restarted
        return 0;
    }
    match message {
        WM_TRAY => {
            if lparam as u32 == WM_RBUTTONUP || lparam as u32 == WM_LBUTTONUP {
                menu(window);
            }
            0
        }
        // DBT_DEVNODES_CHANGED or DBT_DEVICEARRIVAL
        WM_DEVICECHANGE => {
            if wparam == 0x0007 || wparam == 0x8000 {
                if let Some(wake) = ADB_WAKE.get() {
                    let _ = wake.send(());
                }
            }
            1
        }
        WM_DESTROY => {
            PostQuitMessage(0);
            0
        }
        _ => DefWindowProcW(window, message, wparam, lparam),
    }
}

pub fn run() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let has = |flag: &str| args.iter().any(|a| a == flag);
    let stop_name = wide("Local\\BridgeReceiver_Stop");

    unsafe {
        if has("--stop") {
            let event = OpenEventW(EVENT_MODIFY_STATE, 0, stop_name.as_ptr());
            if !event.is_null() {
                SetEvent(event);
                CloseHandle(event);
            }
            return;
        }
        if has("--wifi-on") {
            reg_set("WiFi", 1);
            return;
        }

        let mutex = CreateMutexW(null(), 1, wide("Local\\BridgeReceiver").as_ptr());
        if mutex.is_null() || GetLastError() == ERROR_ALREADY_EXISTS {
            return;
        }
        let stop = CreateEventW(null(), 1, 0, stop_name.as_ptr());
        let mut wsa: WSADATA = zeroed();
        if stop.is_null() || WSAStartup(0x0202, &mut wsa) != 0 {
            return;
        }
        load_settings();

        // A hidden top-level window: message-only windows get no device-change broadcasts.
        let class_name = wide("BridgeReceiverWindow");
        let instance = GetModuleHandleW(null());
        let mut class: WNDCLASSW = zeroed();
        class.lpfnWndProc = Some(window_proc);
        class.hInstance = instance;
        class.lpszClassName = class_name.as_ptr();
        RegisterClassW(&class);
        let _ = TASKBAR_CREATED.set(RegisterWindowMessageW(wide("TaskbarCreated").as_ptr()));
        let window = CreateWindowExW(0, class_name.as_ptr(), class_name.as_ptr(), WS_POPUP, 0, 0, 0, 0,
            null_mut(), null_mut(), instance, null());

        let Ok(listener) = TcpListener::bind(("0.0.0.0", TCP_PORT)) else { return };
        let (wake, changes) = channel();
        let _ = ADB_WAKE.set(wake);
        spawn(move || tcp_server(listener));
        spawn(udp_discovery);
        spawn(bluetooth_server);
        spawn(move || adb_watcher(changes));
        tray(window, NIM_ADD);

        let mut message: MSG = zeroed();
        loop {
            let woke = MsgWaitForMultipleObjects(1, &stop, 0, INFINITE, QS_ALLINPUT);
            if woke != WAIT_OBJECT_0 + 1 {
                break; // stop requested or wait failed
            }
            let mut quit = false;
            while PeekMessageW(&mut message, null_mut(), 0, 0, PM_REMOVE) != 0 {
                quit |= message.message == WM_QUIT;
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
            if quit {
                break;
            }
        }
        // Release held buttons; process exit closes the sockets and threads.
        set_buttons(&mut ACTIVE.lock().unwrap(), 0);
        tray(window, NIM_DELETE);
    }
}
