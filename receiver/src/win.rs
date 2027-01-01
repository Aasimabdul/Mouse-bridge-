use std::ffi::c_void;
use std::io::{self, Read, Write};
use std::mem::{size_of, zeroed};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::ptr::{null, null_mut};

mod ui;
use std::sync::atomic::{AtomicBool, AtomicPtr, AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use bridge_receiver::*;
use windows_sys::core::{GUID, PWSTR};
use windows_sys::Win32::Devices::Bluetooth::*;
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::NetworkManagement::IpHelper::*;
use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
use windows_sys::Win32::Networking::WinSock::*;
use windows_sys::Win32::Security::Cryptography::*;
use windows_sys::Win32::Security::Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW;
use windows_sys::Win32::Security::*;
use windows_sys::Win32::System::RemoteDesktop::WTSGetActiveConsoleSessionId;
use windows_sys::Win32::System::Services::*;
use windows_sys::Win32::System::StationsAndDesktops::*;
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
const SERVICE_NAME: &str = "Bridge";
const USER_STOP: &str = "Local\\BridgeReceiver_Stop";
const AGENT_STOP: &str = "Global\\BridgeReceiver_Stop";
const NO_SESSION: u32 = 0xFFFF_FFFF;
const WM_TRAY: u32 = WM_APP + 1;
const MENU_WIFI: usize = 1;
const MENU_EXIT: usize = 2;
const MENU_FORGET: usize = 3;
const MENU_CODE: usize = 4;
const AGENT_SHOW: &str = "Global\\BridgeReceiver_Show";
const USER_SHOW: &str = "Local\\BridgeReceiver_Show";
const STACK: usize = 64 * 1024;
/// Wi-Fi log-in does elliptic-curve maths and may show a dialog.
const PAIR_STACK: usize = 512 * 1024;
const CREATE_NO_WINDOW_FLAG: u32 = 0x0800_0000;
const REG_KEY: &str = "Software\\Bridge";
const DEVICES_KEY: &str = "Software\\Bridge\\Devices";
/// How long the phone's owner gets to type the code.
const CODE_WAIT: Duration = Duration::from_secs(90);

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
/// True in the SYSTEM process the service starts in the signed-in (or sign-in) session.
static SYSTEM_AGENT: AtomicBool = AtomicBool::new(false);
static PAIRING: AtomicBool = AtomicBool::new(false);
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
    if inputs.is_empty() {
        return;
    }
    let inject = || unsafe { SendInput(inputs.len() as u32, inputs.as_ptr(), size_of::<INPUT>() as i32) };
    if !SYSTEM_AGENT.load(Ordering::Relaxed) {
        inject();
        return;
    }
    // The lock screen, sign-in screen and secure screen saver are separate desktops.
    unsafe {
        let own = GetThreadDesktop(GetCurrentThreadId());
        let current = OpenInputDesktop(0, 0, GENERIC_ALL);
        if current.is_null() {
            inject();
            return;
        }
        let moved = SetThreadDesktop(current) != 0;
        inject();
        if moved {
            SetThreadDesktop(own);
        }
        CloseDesktop(current);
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

/// This PC's address as the peer sees it, if the peer may talk to us at all:
/// loopback, a USB tether, or the local network while Wi-Fi is allowed.
/// Being allowed to talk is not enough to control anything; see `authenticate`.
fn reachable(peer: IpAddr) -> Option<String> {
    let IpAddr::V4(peer) = peer else { return None };
    if peer.is_loopback() {
        return Some("127.0.0.1".into());
    }
    let mut all = interfaces();
    all.sort_by_key(|i| !i.2); // USB first
    all.into_iter()
        .find(|&(ip, prefix, usb)| in_subnet(u32::from(peer), ip, prefix) && (usb || WIFI.load(Ordering::Relaxed)))
        .map(|(ip, _, _)| std::net::Ipv4Addr::from(ip).to_string())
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

/// Pairs a phone that can type the 4-digit code shown in the Bridge window.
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
    let name: String = String::from_utf8_lossy(&name).chars().filter(|c| !c.is_control()).collect();
    // One phone at a time, and only while the code is on screen.
    if PAIRING.swap(true, Ordering::SeqCst) {
        let _ = stream.write_all(b"X");
        return;
    }
    match ui::pairing_state() {
        ui::Pairable::Closed => drop(stream.write_all(b"X")),
        ui::Pairable::Locked => drop(stream.write_all(b"L")),
        ui::Pairable::Open => {
            let mut proof = [0u8; 32];
            if stream.write_all(b"Y").is_ok()
                && stream.write_all(&pairing.public).is_ok()
                && stream.set_read_timeout(Some(CODE_WAIT)).is_ok()
                && stream.read_exact(&mut proof).is_ok()
            {
                if ui::check(&pairing.secret, &proof, &name) {
                    save_secret(device, &pairing.secret);
                    let _ = stream.write_all(b"K");
                } else {
                    let _ = stream.write_all(b"W");
                }
            }
        }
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
        let Ok(peer) = stream.peer_addr() else { continue };
        if reachable(peer.ip()).is_none() {
            continue;
        }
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
        if let Some(ip) = reachable(from.ip()) {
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

fn settings_root() -> HKEY {
    if SYSTEM_AGENT.load(Ordering::Relaxed) { HKEY_LOCAL_MACHINE } else { HKEY_CURRENT_USER }
}

/// Paired secrets let a phone type as SYSTEM, so ordinary programs must not read or add them.
unsafe fn protect_settings() -> bool {
    let sddl = wide("D:PAI(A;CI;KA;;;SY)(A;CI;KA;;;BA)");
    let mut descriptor: PSECURITY_DESCRIPTOR = null_mut();
    if ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl.as_ptr(), 1, &mut descriptor, null_mut()) == 0 {
        return false;
    }
    let mut key: HKEY = null_mut();
    let path = wide(REG_KEY);
    let mut done = RegCreateKeyExW(HKEY_LOCAL_MACHINE, path.as_ptr(), 0, null(), 0, KEY_ALL_ACCESS, null(),
        &mut key, null_mut()) == 0;
    if done {
        let information = DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION;
        done = RegSetKeySecurity(key, information, descriptor) == 0;
        RegCloseKey(key);
    }
    LocalFree(descriptor);
    done
}

fn reg_get(name: &str) -> Option<u32> {
    let (key, name) = (wide(REG_KEY), wide(name));
    let mut value = 0u32;
    let mut size = 4u32;
    let status = unsafe {
        RegGetValueW(settings_root(), key.as_ptr(), name.as_ptr(), RRF_RT_REG_DWORD, null_mut(),
            &mut value as *mut u32 as *mut _, &mut size)
    };
    (status == 0).then_some(value)
}

fn reg_set(name: &str, value: u32) {
    let (key, name) = (wide(REG_KEY), wide(name));
    unsafe {
        RegSetKeyValueW(settings_root(), key.as_ptr(), name.as_ptr(), REG_DWORD,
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
        RegGetValueW(settings_root(), key.as_ptr(), name.as_ptr(), RRF_RT_REG_BINARY, null_mut(),
            secret.as_mut_ptr() as *mut _, &mut size)
    };
    (status == 0 && size as usize == SECRET_LEN).then_some(secret)
}

fn save_secret(device: &[u8; 16], secret: &[u8; SECRET_LEN]) {
    let (key, name) = (wide(DEVICES_KEY), device_value(device));
    unsafe {
        RegSetKeyValueW(settings_root(), key.as_ptr(), name.as_ptr(), REG_BINARY,
            secret.as_ptr() as *const _, SECRET_LEN as u32);
    }
}

fn forget_phones() {
    unsafe { RegDeleteTreeW(settings_root(), wide(DEVICES_KEY).as_ptr()) };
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
    let code = wide("Show pairing code");
    let title = wide(&format!("Bridge on {}", pc_name()));
    let allow = wide("Allow Wi-Fi");
    let forget = wide("Forget paired phones");
    let exit = wide("Exit");
    AppendMenuW(menu, MF_STRING | MF_GRAYED, 0, title.as_ptr());
    AppendMenuW(menu, MF_SEPARATOR, 0, null());
    AppendMenuW(menu, MF_STRING, MENU_CODE, code.as_ptr());
    AppendMenuW(menu, MF_STRING | if wifi { MF_CHECKED } else { 0 }, MENU_WIFI, allow.as_ptr());
    AppendMenuW(menu, MF_STRING, MENU_FORGET, forget.as_ptr());
    // The service would only start it again.
    if !SYSTEM_AGENT.load(Ordering::Relaxed) {
        AppendMenuW(menu, MF_SEPARATOR, 0, null());
        AppendMenuW(menu, MF_STRING, MENU_EXIT, exit.as_ptr());
    }

    let mut at = POINT { x: 0, y: 0 };
    GetCursorPos(&mut at);
    SetForegroundWindow(window);
    let choice = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, at.x, at.y, 0, window, null());
    DestroyMenu(menu);
    match choice as usize {
        MENU_CODE => ui::show(),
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
            if lparam as u32 == WM_RBUTTONUP {
                menu(window);
            } else if lparam as u32 == WM_LBUTTONUP {
                ui::show();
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

// ---------- Windows service ----------

static SERVICE_HANDLE: AtomicPtr<c_void> = AtomicPtr::new(null_mut());
static SERVICE_STOP_EVENT: AtomicPtr<c_void> = AtomicPtr::new(null_mut());

unsafe fn report(state: u32) {
    let mut status: SERVICE_STATUS = zeroed();
    status.dwServiceType = SERVICE_WIN32_OWN_PROCESS;
    status.dwCurrentState = state;
    status.dwControlsAccepted = if state == SERVICE_RUNNING { SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN } else { 0 };
    SetServiceStatus(SERVICE_HANDLE.load(Ordering::SeqCst), &status);
}

unsafe extern "system" fn service_control(control: u32, _: u32, _: *mut c_void, _: *mut c_void) -> u32 {
    if control == SERVICE_CONTROL_STOP || control == SERVICE_CONTROL_SHUTDOWN {
        report(SERVICE_STOP_PENDING);
        SetEvent(SERVICE_STOP_EVENT.load(Ordering::SeqCst));
    }
    0
}

/// Starts the receiver as SYSTEM inside the session that owns the screen and keyboard.
unsafe fn start_agent(session: u32) -> Option<HANDLE> {
    let exe = std::env::current_exe().ok()?;
    let exe = exe.to_str()?;
    let mut own: HANDLE = null_mut();
    if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut own) == 0 {
        return None;
    }
    let mut token: HANDLE = null_mut();
    let copied = DuplicateTokenEx(own, TOKEN_ALL_ACCESS, null(), SecurityImpersonation, TokenPrimary, &mut token);
    CloseHandle(own);
    if copied == 0 {
        return None;
    }
    let mut process: PROCESS_INFORMATION = zeroed();
    let moved = SetTokenInformation(token, TokenSessionId, &session as *const u32 as *const c_void, 4);
    let mut created = 0;
    if moved != 0 {
        let mut desktop = wide("winsta0\\default");
        let mut startup: STARTUPINFOW = zeroed();
        startup.cb = size_of::<STARTUPINFOW>() as u32;
        startup.lpDesktop = desktop.as_mut_ptr();
        let application = wide(exe);
        let mut command = wide(&format!("\"{exe}\" --agent"));
        created = CreateProcessAsUserW(token, application.as_ptr(), command.as_mut_ptr(), null(), null(), 0,
            CREATE_NO_WINDOW_FLAG, null(), null(), &startup, &mut process);
    }
    CloseHandle(token);
    if created == 0 {
        return None;
    }
    CloseHandle(process.hThread);
    Some(process.hProcess)
}

unsafe fn end_agent(process: HANDLE) {
    // Ask first, so that held mouse buttons are released.
    let stop = OpenEventW(EVENT_MODIFY_STATE, 0, wide(AGENT_STOP).as_ptr());
    if !stop.is_null() {
        SetEvent(stop);
        CloseHandle(stop);
    }
    if WaitForSingleObject(process, 3000) != WAIT_OBJECT_0 {
        TerminateProcess(process, 1);
    }
    CloseHandle(process);
}

unsafe extern "system" fn service_body(_: u32, _: *mut PWSTR) {
    let name = wide(SERVICE_NAME);
    let handle = RegisterServiceCtrlHandlerExW(name.as_ptr(), Some(service_control), null());
    if handle.is_null() {
        return;
    }
    SERVICE_HANDLE.store(handle, Ordering::SeqCst);
    let stop = CreateEventW(null(), 1, 0, null());
    SERVICE_STOP_EVENT.store(stop, Ordering::SeqCst);
    report(SERVICE_RUNNING);

    let mut agent: Option<(HANDLE, u32)> = None;
    loop {
        // Signing out, switching user or a crash: put a receiver where the screen now is.
        let session = WTSGetActiveConsoleSessionId();
        if let Some((process, running_in)) = agent {
            if running_in != session || WaitForSingleObject(process, 0) == WAIT_OBJECT_0 {
                end_agent(process);
                agent = None;
            }
        }
        if agent.is_none() && session != NO_SESSION {
            agent = start_agent(session).map(|process| (process, session));
        }
        if WaitForSingleObject(stop, 2000) == WAIT_OBJECT_0 {
            break;
        }
    }
    if let Some((process, _)) = agent {
        end_agent(process);
    }
    report(SERVICE_STOPPED);
}

unsafe fn run_service() {
    let mut name = wide(SERVICE_NAME);
    let table = [
        SERVICE_TABLE_ENTRYW { lpServiceName: name.as_mut_ptr(), lpServiceProc: Some(service_body) },
        SERVICE_TABLE_ENTRYW { lpServiceName: null_mut(), lpServiceProc: None },
    ];
    StartServiceCtrlDispatcherW(table.as_ptr());
}

// ---------- start ----------

/// A hidden top-level window: message-only windows get no device-change broadcasts.
unsafe fn hidden_window() -> HWND {
    let class_name = wide("BridgeReceiverWindow");
    let instance = GetModuleHandleW(null());
    let mut class: WNDCLASSW = zeroed();
    class.lpfnWndProc = Some(window_proc);
    class.hInstance = instance;
    class.lpszClassName = class_name.as_ptr();
    RegisterClassW(&class);
    CreateWindowExW(0, class_name.as_ptr(), class_name.as_ptr(), WS_POPUP, 0, 0, 0, 0,
        null_mut(), null_mut(), instance, null())
}

unsafe fn single_instance(name: &str) -> bool {
    let mutex = CreateMutexW(null(), 1, wide(name).as_ptr());
    !mutex.is_null() && GetLastError() != ERROR_ALREADY_EXISTS
}

/// `adb reverse` runs as the signed-in user, never as SYSTEM: adb.exe lives in folders
/// that the user can write to.
unsafe fn run_adb() {
    if !single_instance("Local\\BridgeAdb") {
        return;
    }
    let (wake, changes) = channel();
    let _ = ADB_WAKE.set(wake);
    hidden_window();
    spawn(move || adb_watcher(changes));
    let mut message: MSG = zeroed();
    while GetMessageW(&mut message, null_mut(), 0, 0) > 0 {
        DispatchMessageW(&message);
    }
}

unsafe fn signal(name: &str) -> bool {
    let event = OpenEventW(EVENT_MODIFY_STATE, 0, wide(name).as_ptr());
    if event.is_null() {
        return false;
    }
    SetEvent(event);
    CloseHandle(event);
    true
}

unsafe fn service_installed() -> bool {
    let manager = OpenSCManagerW(null(), null(), SC_MANAGER_CONNECT);
    if manager.is_null() {
        return false;
    }
    let service = OpenServiceW(manager, wide(SERVICE_NAME).as_ptr(), SERVICE_QUERY_STATUS);
    if !service.is_null() {
        CloseServiceHandle(service);
    }
    CloseServiceHandle(manager);
    !service.is_null()
}

/// True if this launch has nothing left to do.
unsafe fn open_running() -> bool {
    // With the service installed it may still be starting; never compete with it for the port.
    let attempts = if service_installed() { 20 } else { 1 };
    for attempt in 0..attempts {
        if attempt > 0 {
            thread::sleep(Duration::from_millis(500));
        }
        if signal(AGENT_SHOW) || signal(USER_SHOW) {
            return true;
        }
    }
    attempts > 1
}

/// Any signed-in user may ask for the window; nothing else.
unsafe fn show_event(name: &str) -> HANDLE {
    let sddl = wide("D:(A;;GA;;;SY)(A;;GA;;;OW)(A;;0x0002;;;BA)(A;;0x0002;;;IU)");
    let mut descriptor: PSECURITY_DESCRIPTOR = null_mut();
    ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl.as_ptr(), 1, &mut descriptor, null_mut());
    let attributes = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: descriptor,
        bInheritHandle: 0,
    };
    let event = CreateEventW(&attributes, 0, 0, wide(name).as_ptr());
    LocalFree(descriptor);
    event
}

pub fn run() {
    let mode = std::env::args().nth(1).unwrap_or_default();
    unsafe {
        match mode.as_str() {
            "--service" => run_service(),
            "--adb" => run_adb(),
            "--agent" => {
                SYSTEM_AGENT.store(true, Ordering::SeqCst);
                if protect_settings() {
                    run_receiver(AGENT_STOP, "Local\\BridgeReceiverAgent");
                }
            }
            "--stop" => {
                let event = OpenEventW(EVENT_MODIFY_STATE, 0, wide(USER_STOP).as_ptr());
                if !event.is_null() {
                    SetEvent(event);
                    CloseHandle(event);
                }
            }
            "--snapshot" => {
                if let Some(path) = std::env::args().nth(2) {
                    ui::snapshot(&path);
                }
            }
            // Opened by a person: show the code of whichever receiver is running.
            _ => {
                if !open_running() {
                    // Without the service: works on the unlocked desktop only.
                    run_receiver(USER_STOP, "Local\\BridgeReceiver");
                }
            }
        }
    }
}

unsafe fn run_receiver(stop_name: &str, instance_name: &str) {
    if !single_instance(instance_name) {
        return;
    }
    let stop = CreateEventW(null(), 1, 0, wide(stop_name).as_ptr());
    let mut wsa: WSADATA = zeroed();
    if stop.is_null() || WSAStartup(0x0202, &mut wsa) != 0 {
        return;
    }
    load_settings();

    let _ = TASKBAR_CREATED.set(RegisterWindowMessageW(wide("TaskbarCreated").as_ptr()));
    let window = hidden_window();
    // Explorer is less privileged than SYSTEM; let its tray messages through.
    ChangeWindowMessageFilterEx(window, WM_TRAY, MSGFLT_ALLOW, null_mut());
    ChangeWindowMessageFilterEx(window, *TASKBAR_CREATED.get().unwrap_or(&0), MSGFLT_ALLOW, null_mut());

    // Right after a restart of the agent the old socket may take a moment to go.
    let Some(listener) = (0..10).find_map(|attempt| {
        if attempt > 0 {
            thread::sleep(Duration::from_millis(500));
        }
        TcpListener::bind(("0.0.0.0", TCP_PORT)).ok()
    }) else {
        return;
    };
    spawn(move || tcp_server(listener));
    spawn(udp_discovery);
    spawn(bluetooth_server);
    if !SYSTEM_AGENT.load(Ordering::Relaxed) {
        let (wake, changes) = channel();
        let _ = ADB_WAKE.set(wake);
        spawn(move || adb_watcher(changes));
    }
    tray(window, NIM_ADD);

    let system = SYSTEM_AGENT.load(Ordering::Relaxed);
    let show = show_event(if system { AGENT_SHOW } else { USER_SHOW });
    if !system {
        ui::show(); // a person started it
    }
    let events = [stop, show];
    let count = if show.is_null() { 1 } else { 2 };

    let mut message: MSG = zeroed();
    loop {
        let woke = MsgWaitForMultipleObjects(count, events.as_ptr(), 0, INFINITE, QS_ALLINPUT);
        if count == 2 && woke == WAIT_OBJECT_0 + 1 {
            ui::show();
            continue;
        }
        if woke != WAIT_OBJECT_0 + count {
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
