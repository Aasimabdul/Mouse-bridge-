//! The window with the 4-digit code, drawn with plain GDI (see the Figma file "Bridge UI").
//! Pairing is only possible while this window is on screen.

use super::*;
use windows_sys::Win32::Graphics::Gdi::*;

const WIDTH: i32 = 400;
const HEIGHT: i32 = 520;
const OPEN_FOR: Duration = Duration::from_secs(300);
const LOCKED_FOR: Duration = Duration::from_secs(60);

const BACKGROUND: u32 = rgb(0x111214);
const CARD: u32 = rgb(0x1C1D21);
const KEY: u32 = rgb(0x26282D);
const INK: u32 = rgb(0xF2F2F3);
const MUTED: u32 = rgb(0x8D9098);
const GREEN: u32 = rgb(0x3FB950);

const fn rgb(c: u32) -> u32 {
    (c >> 16) | (c & 0xFF00) | ((c & 0xFF) << 16)
}

struct State {
    code: String,
    /// When the window was opened; `None` while it is hidden.
    opened: Option<Instant>,
    wrong: u32,
    locked: Option<Instant>,
    note: String,
}

static STATE: Mutex<State> =
    Mutex::new(State { code: String::new(), opened: None, wrong: 0, locked: None, note: String::new() });
static WINDOW: AtomicPtr<c_void> = AtomicPtr::new(null_mut());

fn new_code() -> String {
    // Lets the automated test type a known code; only administrators can set it.
    if let Some(fixed) = reg_get("TestCode") {
        return format!("{:04}", fixed % 10_000);
    }
    let value = random::<4>().map_or(0, u32::from_le_bytes);
    format!("{:04}", value % 10_000)
}

pub enum Pairable {
    Open,
    Closed,
    Locked,
}

pub fn pairing_state() -> Pairable {
    let state = STATE.lock().unwrap();
    if state.locked.is_some_and(|at| at.elapsed() < LOCKED_FOR) {
        Pairable::Locked
    } else if state.opened.is_some_and(|at| at.elapsed() < OPEN_FOR) {
        Pairable::Open
    } else {
        Pairable::Closed
    }
}

/// Did the phone type the code on screen?
pub fn check(secret: &[u8], proof: &[u8], name: &str) -> bool {
    let mut state = STATE.lock().unwrap();
    let open = state.opened.is_some() && !state.locked.is_some_and(|at| at.elapsed() < LOCKED_FOR);
    if !open {
        return false;
    }
    if same(proof, &code_proof(secret, &state.code)) {
        state.wrong = 0;
        state.note = format!("Paired with {name}");
        state.code = new_code();
        return true;
    }
    state.wrong += 1;
    if state.wrong % CODE_TRIES == 0 {
        state.locked = Some(Instant::now());
        state.code = new_code();
        state.note = "Too many wrong codes. Wait a minute.".into();
    } else {
        state.note = "Wrong code, try again".into();
    }
    false
}

/// Opens the window, creating it the first time. Call on the message loop's thread.
pub fn show() {
    {
        let mut state = STATE.lock().unwrap();
        if state.opened.is_none() {
            state.code = new_code();
            state.note.clear();
        }
        state.opened = Some(Instant::now());
    }
    unsafe {
        let mut window = WINDOW.load(Ordering::SeqCst);
        if window.is_null() {
            window = create();
            WINDOW.store(window, Ordering::SeqCst);
        }
        if window.is_null() {
            return;
        }
        SetTimer(window, 1, 500, None);
        ShowWindow(window, SW_SHOWNORMAL);
        SetWindowPos(window, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        SetForegroundWindow(window);
        InvalidateRect(window, null(), 0);
    }
}

unsafe fn hide(window: HWND) {
    STATE.lock().unwrap().opened = None;
    KillTimer(window, 1);
    ShowWindow(window, SW_HIDE);
}

unsafe fn scale() -> i32 {
    let screen = GetDC(null_mut());
    let dpi = GetDeviceCaps(screen, LOGPIXELSY as i32);
    ReleaseDC(null_mut(), screen);
    dpi.max(96)
}

unsafe fn create() -> HWND {
    SetProcessDPIAware();
    let class_name = wide("BridgeCodeWindow");
    let instance = GetModuleHandleW(null());
    let mut class: WNDCLASSW = zeroed();
    class.lpfnWndProc = Some(window_proc);
    class.hInstance = instance;
    class.lpszClassName = class_name.as_ptr();
    class.hCursor = LoadCursorW(null_mut(), IDC_ARROW);
    class.hIcon = LoadIconW(instance, 1 as *const u16);
    RegisterClassW(&class);
    let style = WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX;
    let dpi = scale();
    let mut size = RECT { left: 0, top: 0, right: WIDTH * dpi / 96, bottom: HEIGHT * dpi / 96 };
    AdjustWindowRect(&mut size, style, 0);
    let (width, height) = (size.right - size.left, size.bottom - size.top);
    let x = (GetSystemMetrics(SM_CXSCREEN) - width) / 2;
    let y = (GetSystemMetrics(SM_CYSCREEN) - height) / 2;
    let window = CreateWindowExW(0, class_name.as_ptr(), wide("Bridge").as_ptr(), style, x, y, width, height,
        null_mut(), null_mut(), instance, null());
    // Other programs must not be able to read the code off the screen.
    if !window.is_null() {
        SetWindowDisplayAffinity(window, 0x11 /* WDA_EXCLUDEFROMCAPTURE */);
    }
    window
}

unsafe extern "system" fn window_proc(window: HWND, message: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    match message {
        WM_PAINT => {
            let mut paint: PAINTSTRUCT = zeroed();
            let screen = BeginPaint(window, &mut paint);
            let dpi = scale();
            let (width, height) = (WIDTH * dpi / 96, HEIGHT * dpi / 96);
            // Drawn off screen first, so nothing flickers.
            let memory = CreateCompatibleDC(screen);
            let bitmap = CreateCompatibleBitmap(screen, width, height);
            let previous = SelectObject(memory, bitmap);
            draw(memory, dpi);
            BitBlt(screen, 0, 0, width, height, memory, 0, 0, SRCCOPY);
            SelectObject(memory, previous);
            DeleteObject(bitmap);
            DeleteDC(memory);
            EndPaint(window, &paint);
            0
        }
        WM_LBUTTONUP => {
            let dpi = scale();
            let x = (lparam & 0xFFFF) as i16 as i32 * 96 / dpi;
            let y = ((lparam >> 16) & 0xFFFF) as i16 as i32 * 96 / dpi;
            if (20..380).contains(&x) && (344..400).contains(&y) {
                set_wifi(!WIFI.load(Ordering::Relaxed));
            } else if (20..380).contains(&x) && (412..460).contains(&y) {
                forget_phones();
                STATE.lock().unwrap().note = "Paired phones removed".into();
            }
            InvalidateRect(window, null(), 0);
            0
        }
        WM_TIMER => {
            let expired = STATE.lock().unwrap().opened.is_some_and(|at| at.elapsed() >= OPEN_FOR);
            if expired {
                hide(window);
            } else {
                InvalidateRect(window, null(), 0);
            }
            0
        }
        WM_CLOSE => {
            hide(window);
            0
        }
        _ => DefWindowProcW(window, message, wparam, lparam),
    }
}

/// Rounded rectangle in 96-dpi coordinates.
unsafe fn block(dc: HDC, dpi: i32, x: i32, y: i32, w: i32, h: i32, radius: i32, color: u32) {
    let s = |v: i32| v * dpi / 96;
    let brush = CreateSolidBrush(color);
    let old_brush = SelectObject(dc, brush);
    let old_pen = SelectObject(dc, GetStockObject(NULL_PEN));
    RoundRect(dc, s(x), s(y), s(x + w) + 1, s(y + h) + 1, s(radius * 2), s(radius * 2));
    SelectObject(dc, old_pen);
    SelectObject(dc, old_brush);
    DeleteObject(brush);
}

#[allow(clippy::too_many_arguments)]
unsafe fn label(dc: HDC, dpi: i32, text: &str, x: i32, y: i32, w: i32, size: i32, bold: bool, color: u32, center: bool) {
    let s = |v: i32| v * dpi / 96;
    let font = CreateFontW(-s(size), 0, 0, 0, if bold { 700 } else { 400 }, 0, 0, 0, DEFAULT_CHARSET as _, 0, 0,
        CLEARTYPE_QUALITY as _, 0, wide("Segoe UI").as_ptr());
    let old = SelectObject(dc, font);
    SetTextColor(dc, color);
    SetBkMode(dc, TRANSPARENT as _);
    let mut area = RECT { left: s(x), top: s(y), right: s(x + w), bottom: s(y + size * 2) };
    let text = wide(text);
    let align = if center { DT_CENTER } else { DT_LEFT };
    DrawTextW(dc, text.as_ptr(), -1, &mut area, align | DT_SINGLELINE | DT_NOPREFIX | DT_END_ELLIPSIS);
    SelectObject(dc, old);
    DeleteObject(font);
}

unsafe fn draw(dc: HDC, dpi: i32) {
    let (code, note, locked) = {
        let state = STATE.lock().unwrap();
        (state.code.clone(), state.note.clone(), state.locked.is_some_and(|at| at.elapsed() < LOCKED_FOR))
    };
    let connected = ACTIVE.lock().unwrap().id != 0;
    let wifi = WIFI.load(Ordering::Relaxed);

    block(dc, dpi, -8, -8, WIDTH + 16, HEIGHT + 16, 0, BACKGROUND);
    label(dc, dpi, "Bridge", 28, 24, 340, 26, true, INK, false);
    label(dc, dpi, &pc_name(), 28, 60, 340, 14, false, MUTED, false);

    block(dc, dpi, 20, 96, 360, 232, 20, CARD);
    label(dc, dpi, "Type this code on your phone", 20, 118, 360, 16, false, MUTED, true);
    for (i, digit) in code.chars().enumerate() {
        let x = 48 + i as i32 * 78;
        block(dc, dpi, x, 164, 70, 90, 16, KEY);
        let digit = if locked { "–".to_string() } else { digit.to_string() };
        label(dc, dpi, &digit, x, 182, 70, 42, true, INK, true);
    }
    let (status, color) = if !note.is_empty() {
        (note, if locked { MUTED } else { INK })
    } else if connected {
        ("● Phone connected".to_string(), GREEN)
    } else {
        ("● Waiting for your phone".to_string(), MUTED)
    };
    label(dc, dpi, &status, 30, 282, 340, 14, false, color, true);

    block(dc, dpi, 20, 344, 360, 56, 16, CARD);
    label(dc, dpi, "Allow Wi-Fi", 40, 361, 200, 16, false, INK, false);
    block(dc, dpi, 316, 360, 44, 24, 12, if wifi { GREEN } else { KEY });
    block(dc, dpi, if wifi { 338 } else { 318 }, 362, 20, 20, 10, INK);

    block(dc, dpi, 20, 412, 360, 48, 16, CARD);
    label(dc, dpi, "Forget paired phones", 20, 425, 360, 15, true, INK, true);
    label(dc, dpi, "Closing this window keeps Bridge running.", 20, 478, 360, 13, false, MUTED, true);
}

/// Saves a picture of the window as a BMP, for checking the layout without a screen.
pub fn snapshot(path: &str) {
    WIFI.store(true, Ordering::Relaxed);
    STATE.lock().unwrap().code = "4827".into();
    unsafe {
        let dpi = 96;
        let screen = GetDC(null_mut());
        let memory = CreateCompatibleDC(screen);
        let bitmap = CreateCompatibleBitmap(screen, WIDTH, HEIGHT);
        let previous = SelectObject(memory, bitmap);
        draw(memory, dpi);
        SelectObject(memory, previous);
        let mut info: BITMAPINFO = zeroed();
        info.bmiHeader.biSize = size_of::<BITMAPINFOHEADER>() as u32;
        info.bmiHeader.biWidth = WIDTH;
        info.bmiHeader.biHeight = HEIGHT;
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        let mut pixels = vec![0u8; (WIDTH * HEIGHT * 4) as usize];
        GetDIBits(memory, bitmap, 0, HEIGHT as u32, pixels.as_mut_ptr() as *mut _, &mut info, DIB_RGB_COLORS);
        let mut file = b"BM".to_vec();
        file.extend_from_slice(&(54 + pixels.len() as u32).to_le_bytes());
        file.extend_from_slice(&[0; 4]);
        for value in [54u32, 40, WIDTH as u32, HEIGHT as u32] {
            file.extend_from_slice(&value.to_le_bytes());
        }
        file.extend_from_slice(&[1, 0, 32, 0]);
        file.extend_from_slice(&[0; 24]);
        file.extend_from_slice(&pixels);
        let _ = std::fs::write(path, file);
        DeleteObject(bitmap);
        DeleteDC(memory);
        ReleaseDC(null_mut(), screen);
    }
}
