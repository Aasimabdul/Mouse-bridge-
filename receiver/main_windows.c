/*
 * MouseBridge USB Receiver for Windows
 *
 * Tiny, invisible (no console window), low-RAM Win32 background server.
 * Transports: USB (ADB reverse or RNDIS/NCM tethering), Bluetooth RFCOMM
 * (paired devices only) and Wi-Fi (off by default, needs a PIN).
 * A tray icon turns Wi-Fi on and shows the PIN.
 *
 * Flags:
 *   (none)   Start silently in the background (single-instance).
 *   --stop   Signal any running instance to release buttons and exit.
 */

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0601
#endif

#include <winsock2.h>
#include <ws2tcpip.h>
#include <ws2bth.h>
#include <iphlpapi.h>
#include <windows.h>
#include <dbt.h>
#include <mstcpip.h>
#include <shellapi.h>
#include <wincrypt.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "protocol.h"

#ifdef _MSC_VER
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "iphlpapi.lib")
#pragma comment(lib, "user32.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "kernel32.lib")
#endif

#ifndef IF_TYPE_IEEE80211
#define IF_TYPE_IEEE80211 71
#endif
#ifndef IF_TYPE_SOFTWARE_LOOPBACK
#define IF_TYPE_SOFTWARE_LOOPBACK 24
#endif
#ifndef MOUSEEVENTF_HWHEEL
#define MOUSEEVENTF_HWHEEL 0x01000
#endif

#define MB_MUTEX_NAME      L"Local\\MouseBridgeReceiver_v1"
#define MB_STOP_EVENT_NAME L"Local\\MouseBridgeReceiver_Stop_v1"
#define MB_WINDOW_CLASS    L"MouseBridgeHiddenMsgWindow"
#define MB_ADB_TIMER_ID    1
#define MB_ADB_DEBOUNCE_MS 1200
#define MB_MAX_USB_IFACES  16
#define MB_WM_TRAY         (WM_APP + 1)
#define MB_MENU_WIFI       1
#define MB_MENU_EXIT       2
#define MB_REG_KEY         L"Software\\MouseBridge"
#define MB_MAX_PENDING     4
#define MB_MAX_FAILURES    5
#define MB_LOCKOUT_MS      60000

/* Same UUID as BT_SERVICE in the Android app. */
static const GUID MB_BT_SERVICE =
    { 0x6b1f8c2a, 0x4d3e, 0x4a57, { 0x9c, 0x1b, 0x7e, 0x2a, 0x5d, 0x90, 0xb4, 0xf1 } };

typedef struct usb_iface {
    uint32_t ip_host;
    uint32_t mask_host;
    char     ip_str[16];
} usb_iface_t;

static volatile LONG g_running = 1;
static HANDLE g_stop_event = NULL;
static HANDLE g_adb_event = NULL;
static HWND   g_msg_hwnd = NULL;
static SOCKET g_tcp_listen = INVALID_SOCKET;
static SOCKET g_udp_sock = INVALID_SOCKET;

static CRITICAL_SECTION g_client_cs;
static SOCKET  g_active_sock = INVALID_SOCKET;
static uint8_t g_held_buttons = 0;
static WCHAR   g_high_surrogate = 0;
static volatile LONG g_wifi_enabled = 0;
static volatile LONG g_pending_auth = 0;
static char    g_pin[MB_PIN_LEN + 1];
static int     g_failures = 0;
static DWORD   g_locked_at = 0;
static SOCKET  g_bt_listen = INVALID_SOCKET;
static UINT    g_taskbar_created = 0;

static void wide_to_ascii(const WCHAR *src, char *dst, size_t dst_cap) {
    if (!dst || dst_cap == 0) return;
    dst[0] = '\0';
    if (!src) return;
    size_t i = 0;
    while (src[i] && i + 1 < dst_cap) {
        WCHAR ch = src[i];
        dst[i] = (ch < 128) ? (char)ch : '?';
        ++i;
    }
    dst[i] = '\0';
}

static void enable_dpi_awareness(void) {
    HMODULE user32 = GetModuleHandleW(L"user32.dll");
    if (!user32) return;
    typedef BOOL (WINAPI *set_ctx_fn)(HANDLE);
    typedef BOOL (WINAPI *set_dpi_fn)(void);
    set_ctx_fn set_ctx = (set_ctx_fn)(void *)GetProcAddress(user32, "SetProcessDpiAwarenessContext");
    if (set_ctx) {
        /* DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 == (HANDLE)-4 */
        if (set_ctx((HANDLE)(LONG_PTR)-4)) return;
    }
    set_dpi_fn set_dpi = (set_dpi_fn)(void *)GetProcAddress(user32, "SetProcessDPIAware");
    if (set_dpi) set_dpi();
}

static size_t collect_ifaces(usb_iface_t out[MB_MAX_USB_IFACES], int usb_only) {
    ULONG buf_len = 16384;
    IP_ADAPTER_ADDRESSES *addrs = NULL;
    DWORD ret = ERROR_BUFFER_OVERFLOW;

    for (int attempt = 0; attempt < 3; ++attempt) {
        addrs = (IP_ADAPTER_ADDRESSES *)HeapAlloc(GetProcessHeap(), 0, buf_len);
        if (!addrs) return 0;
        ret = GetAdaptersAddresses(
            AF_INET,
            GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
            NULL,
            addrs,
            &buf_len
        );
        if (ret == ERROR_SUCCESS) break;
        HeapFree(GetProcessHeap(), 0, addrs);
        addrs = NULL;
        if (ret != ERROR_BUFFER_OVERFLOW) return 0;
    }
    if (!addrs) return 0;

    size_t count = 0;
    for (IP_ADAPTER_ADDRESSES *a = addrs; a && count < MB_MAX_USB_IFACES; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp) continue;
        if (a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
        if (usb_only && a->IfType == IF_TYPE_IEEE80211) continue;

        char desc[256];
        char friendly[256];
        wide_to_ascii(a->Description, desc, sizeof(desc));
        wide_to_ascii(a->FriendlyName, friendly, sizeof(friendly));
        if (usb_only && !mb_is_usb_adapter_name(desc) && !mb_is_usb_adapter_name(friendly)) continue;

        for (IP_ADAPTER_UNICAST_ADDRESS *u = a->FirstUnicastAddress; u && count < MB_MAX_USB_IFACES; u = u->Next) {
            if (!u->Address.lpSockaddr || u->Address.lpSockaddr->sa_family != AF_INET) continue;
            struct sockaddr_in *sin = (struct sockaddr_in *)u->Address.lpSockaddr;
            uint32_t ip_host = ntohl(sin->sin_addr.s_addr);
            if (ip_host == 0 || mb_is_loopback_ipv4_host(ip_host)) continue;

            unsigned prefix = u->OnLinkPrefixLength;
            uint32_t mask_host = mb_prefix_to_mask_host(prefix);
            if (mask_host == 0) mask_host = 0xFFFFFF00u;

            usb_iface_t *dst = &out[count];
            dst->ip_host = ip_host;
            dst->mask_host = mask_host;
            snprintf(dst->ip_str, sizeof(dst->ip_str), "%u.%u.%u.%u",
                (unsigned)((ip_host >> 24) & 0xFFu),
                (unsigned)((ip_host >> 16) & 0xFFu),
                (unsigned)((ip_host >> 8) & 0xFFu),
                (unsigned)(ip_host & 0xFFu));
            ++count;
        }
    }

    HeapFree(GetProcessHeap(), 0, addrs);
    return count;
}

typedef enum { MB_PEER_REJECT, MB_PEER_TRUSTED, MB_PEER_NEEDS_PIN } mb_peer_t;

/* Loopback and USB peers are trusted; other local-subnet peers only when Wi-Fi is on. */
static mb_peer_t classify_peer(const struct sockaddr_in *peer, char out_ip[16]) {
    if (!peer || peer->sin_family != AF_INET) return MB_PEER_REJECT;
    uint32_t peer_host = ntohl(peer->sin_addr.s_addr);
    if (mb_is_loopback_ipv4_host(peer_host)) {
        if (out_ip) strcpy(out_ip, "127.0.0.1");
        return MB_PEER_TRUSTED;
    }

    int wifi = InterlockedCompareExchange(&g_wifi_enabled, 0, 0) != 0;
    for (int usb_only = 1; usb_only >= (wifi ? 0 : 1); --usb_only) {
        usb_iface_t ifaces[MB_MAX_USB_IFACES];
        size_t n = collect_ifaces(ifaces, usb_only);
        for (size_t i = 0; i < n; ++i) {
            if (mb_ipv4_in_subnet_host(peer_host, ifaces[i].ip_host, ifaces[i].mask_host)) {
                if (out_ip) strcpy(out_ip, ifaces[i].ip_str);
                return usb_only ? MB_PEER_TRUSTED : MB_PEER_NEEDS_PIN;
            }
        }
    }
    return MB_PEER_REJECT;
}

static void send_mouse_input(DWORD flags, LONG dx, LONG dy, DWORD data) {
    INPUT in;
    memset(&in, 0, sizeof(in));
    in.type = INPUT_MOUSE;
    in.mi.dx = dx;
    in.mi.dy = dy;
    in.mi.mouseData = data;
    in.mi.dwFlags = flags;
    SendInput(1, &in, sizeof(in));
}

static void fill_key(INPUT *in, WORD vk, WORD scan, DWORD flags) {
    memset(in, 0, sizeof(*in));
    in->type = INPUT_KEYBOARD;
    in->ki.wVk = vk;
    in->ki.wScan = scan;
    in->ki.dwFlags = flags;
}

static void fill_vkey(INPUT *in, WORD vk, int up) {
    DWORD flags = up ? KEYEVENTF_KEYUP : 0;
    /* Navigation and Windows keys are "extended"; without this they act like numpad keys. */
    if ((vk >= VK_PRIOR && vk <= VK_DOWN) || vk == VK_INSERT || vk == VK_DELETE || vk == VK_LWIN) {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    fill_key(in, vk, (WORD)MapVirtualKeyW(vk, MAPVK_VK_TO_VSC), flags);
}

/* A whole tap (modifiers down, key, modifiers up) in one call, so no key can stick. */
static void send_key_tap(WORD vk, unsigned modifiers) {
    static const struct { unsigned bit; WORD vk; } mods[] = {
        { MB_MOD_CTRL, VK_CONTROL }, { MB_MOD_SHIFT, VK_SHIFT },
        { MB_MOD_ALT, VK_MENU }, { MB_MOD_WIN, VK_LWIN }
    };
    if (vk == 0 || vk > 0xFE) return;

    INPUT in[10];
    UINT n = 0;
    for (int i = 0; i < 4; ++i) {
        if (modifiers & mods[i].bit) fill_vkey(&in[n++], mods[i].vk, 0);
    }
    fill_vkey(&in[n++], vk, 0);
    fill_vkey(&in[n++], vk, 1);
    for (int i = 3; i >= 0; --i) {
        if (modifiers & mods[i].bit) fill_vkey(&in[n++], mods[i].vk, 1);
    }

    /* Windows ignores injected Win+L, so lock directly. */
    if (vk == 'L' && modifiers == MB_MOD_WIN) {
        LockWorkStation();
        return;
    }
    SendInput(n, in, sizeof(INPUT));
}

static void send_char_locked(WCHAR unit) {
    if (unit >= 0xD800 && unit <= 0xDBFF) { /* first half of an emoji: wait for the second */
        g_high_surrogate = unit;
        return;
    }
    WCHAR units[2];
    int count = 0;
    if (unit >= 0xDC00 && unit <= 0xDFFF) {
        if (!g_high_surrogate) return;
        units[count++] = g_high_surrogate;
    }
    units[count++] = unit;
    g_high_surrogate = 0;

    INPUT in[4];
    UINT n = 0;
    for (int i = 0; i < count; ++i) {
        fill_key(&in[n++], 0, units[i], KEYEVENTF_UNICODE);
        fill_key(&in[n++], 0, units[i], KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
    }
    SendInput(n, in, sizeof(INPUT));
}

static void apply_buttons_locked(uint8_t next_buttons) {
    mb_button_diff_t d = mb_diff_buttons(g_held_buttons, next_buttons);
    if (d.pressed == 0 && d.released == 0) return;

    DWORD flags = 0;
    if (d.pressed  & MB_BTN_LEFT)   flags |= MOUSEEVENTF_LEFTDOWN;
    if (d.released & MB_BTN_LEFT)   flags |= MOUSEEVENTF_LEFTUP;
    if (d.pressed  & MB_BTN_RIGHT)  flags |= MOUSEEVENTF_RIGHTDOWN;
    if (d.released & MB_BTN_RIGHT)  flags |= MOUSEEVENTF_RIGHTUP;
    if (d.pressed  & MB_BTN_MIDDLE) flags |= MOUSEEVENTF_MIDDLEDOWN;
    if (d.released & MB_BTN_MIDDLE) flags |= MOUSEEVENTF_MIDDLEUP;

    if (flags != 0) send_mouse_input(flags, 0, 0, 0);
    g_held_buttons = d.next_state;
}

static void dispatch_packet(SOCKET sock, const mb_packet_t *pkt) {
    switch (pkt->type) {
    case MB_PKT_PING:
        break;
    case MB_PKT_MOVE:
        if (pkt->dx != 0 || pkt->dy != 0) {
            send_mouse_input(MOUSEEVENTF_MOVE, (LONG)pkt->dx, (LONG)pkt->dy, 0);
        }
        break;
    case MB_PKT_BUTTONS:
        EnterCriticalSection(&g_client_cs);
        if (g_active_sock == sock) {
            apply_buttons_locked(pkt->buttons);
        }
        LeaveCriticalSection(&g_client_cs);
        break;
    case MB_PKT_WHEEL:
        if (pkt->wheel != 0) {
            send_mouse_input(MOUSEEVENTF_WHEEL, 0, 0, (DWORD)((int32_t)pkt->wheel * WHEEL_DELTA));
        }
        break;
    case MB_PKT_HWHEEL:
        if (pkt->wheel != 0) {
            send_mouse_input(MOUSEEVENTF_HWHEEL, 0, 0, (DWORD)((int32_t)pkt->wheel * WHEEL_DELTA));
        }
        break;
    case MB_PKT_KEY:
    case MB_PKT_CHAR:
        EnterCriticalSection(&g_client_cs);
        if (g_active_sock == sock) {
            if (pkt->type == MB_PKT_KEY) {
                send_key_tap((WORD)pkt->dx, (unsigned)(uint16_t)pkt->dy);
            } else if (pkt->dx != 0) {
                send_char_locked((WCHAR)(uint16_t)pkt->dx);
            }
        }
        LeaveCriticalSection(&g_client_cs);
        break;
    default:
        break;
    }
}

static int recv_exact(SOCKET s, uint8_t *buf, size_t len) {
    size_t got = 0;
    while (got < len && InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        int n = recv(s, (char *)(buf + got), (int)(len - got), 0);
        if (n <= 0) return 0;
        got += (size_t)n;
    }
    return got == len;
}

static void configure_tcp_client(SOCKET s) {
    BOOL nodelay = TRUE;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&nodelay, sizeof(nodelay));

    BOOL keepalive = TRUE;
    setsockopt(s, SOL_SOCKET, SO_KEEPALIVE, (const char *)&keepalive, sizeof(keepalive));

    struct tcp_keepalive ka;
    DWORD bytes_returned = 0;
    ka.onoff = 1;
    ka.keepalivetime = 5000;
    ka.keepaliveinterval = 1000;
    WSAIoctl(s, SIO_KEEPALIVE_VALS, &ka, sizeof(ka), NULL, 0, &bytes_returned, NULL, NULL);
}

/* Checked under the lock so parallel connections cannot dodge the lockout. */
static int check_pin(const uint8_t raw[MB_PACKET_SIZE]) {
    int ok = 0;
    EnterCriticalSection(&g_client_cs);
    if (g_failures >= MB_MAX_FAILURES && GetTickCount() - g_locked_at >= MB_LOCKOUT_MS) g_failures = 0;
    if (g_failures < MB_MAX_FAILURES) {
        ok = mb_auth_ok(raw, g_pin);
        if (ok) g_failures = 0;
        else if (++g_failures == MB_MAX_FAILURES) g_locked_at = GetTickCount();
    }
    LeaveCriticalSection(&g_client_cs);
    return ok;
}

/* Runs before the client may replace the active one or inject anything. */
static int authenticate(SOCKET s) {
    DWORD timeout = 3000;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout, sizeof(timeout));
    uint8_t raw[MB_PACKET_SIZE];
    if (!recv_exact(s, raw, sizeof(raw)) || !check_pin(raw)) return 0;
    const char ok = MB_AUTH_OK;
    if (send(s, &ok, 1, 0) != 1) return 0;
    timeout = 0;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout, sizeof(timeout));
    return 1;
}

static void serve_client(SOCKET s) {
    configure_tcp_client(s);

    EnterCriticalSection(&g_client_cs);
    SOCKET prev = g_active_sock;
    g_active_sock = s;
    g_high_surrogate = 0;
    apply_buttons_locked(0);
    LeaveCriticalSection(&g_client_cs);
    if (prev != INVALID_SOCKET && prev != s) {
        shutdown(prev, SD_BOTH);
        closesocket(prev);
    }

    uint8_t raw[MB_PACKET_SIZE];
    mb_packet_t pkt;
    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        if (!recv_exact(s, raw, sizeof(raw))) break;
        mb_decode_packet(raw, &pkt);
        dispatch_packet(s, &pkt);
    }

    EnterCriticalSection(&g_client_cs);
    if (g_active_sock == s) {
        apply_buttons_locked(0);
        g_active_sock = INVALID_SOCKET;
    }
    LeaveCriticalSection(&g_client_cs);

    closesocket(s);
}

static DWORD WINAPI client_thread(LPVOID param) {
    serve_client((SOCKET)(uintptr_t)param);
    return 0;
}

static DWORD WINAPI wifi_client_thread(LPVOID param) {
    SOCKET s = (SOCKET)(uintptr_t)param;
    int ok = authenticate(s);
    InterlockedDecrement(&g_pending_auth);
    if (ok) serve_client(s);
    else closesocket(s);
    return 0;
}

static void start_client(SOCKET c, LPTHREAD_START_ROUTINE routine) {
    HANDLE th = CreateThread(NULL, 65536, routine, (LPVOID)(uintptr_t)c, 0, NULL);
    if (th) {
        CloseHandle(th);
    } else {
        if (routine == wifi_client_thread) InterlockedDecrement(&g_pending_auth);
        closesocket(c);
    }
}

static DWORD WINAPI bluetooth_server_thread(LPVOID param) {
    (void)param;
    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        SOCKET ls = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
        SOCKADDR_BTH addr;
        int len = sizeof(addr);
        ULONG on = TRUE;
        memset(&addr, 0, sizeof(addr));
        addr.addressFamily = AF_BTH;
        addr.port = BT_PORT_ANY;

        if (ls != INVALID_SOCKET
            /* Only paired devices, over an encrypted link. */
            && setsockopt(ls, SOL_RFCOMM, SO_BTH_AUTHENTICATE, (const char *)&on, sizeof(on)) == 0
            && setsockopt(ls, SOL_RFCOMM, SO_BTH_ENCRYPT, (const char *)&on, sizeof(on)) == 0
            && bind(ls, (struct sockaddr *)&addr, sizeof(addr)) == 0
            && getsockname(ls, (struct sockaddr *)&addr, &len) == 0
            && listen(ls, 2) == 0) {
            CSADDR_INFO info;
            WSAQUERYSETW service;
            GUID id = MB_BT_SERVICE;
            memset(&info, 0, sizeof(info));
            info.LocalAddr.lpSockaddr = (LPSOCKADDR)&addr;
            info.LocalAddr.iSockaddrLength = sizeof(addr);
            info.iSocketType = SOCK_STREAM;
            info.iProtocol = BTHPROTO_RFCOMM;
            memset(&service, 0, sizeof(service));
            service.dwSize = sizeof(service);
            service.lpszServiceInstanceName = L"MouseBridge";
            service.lpServiceClassId = &id;
            service.dwNameSpace = NS_BTH;
            service.dwNumberOfCsAddrs = 1;
            service.lpcsaBuffer = &info;

            if (WSASetServiceW(&service, RNRSERVICE_REGISTER, 0) == 0) {
                g_bt_listen = ls;
                while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
                    SOCKET c = accept(ls, NULL, NULL);
                    if (c == INVALID_SOCKET) break;
                    start_client(c, client_thread);
                }
                g_bt_listen = INVALID_SOCKET;
                WSASetServiceW(&service, RNRSERVICE_DELETE, 0);
            }
        }
        if (ls != INVALID_SOCKET) closesocket(ls);
        /* No adapter, or Bluetooth is off: try again later. */
        if (WaitForSingleObject(g_stop_event, 10000) != WAIT_TIMEOUT) break;
    }
    return 0;
}

static DWORD WINAPI udp_discovery_thread(LPVOID param) {
    (void)param;
    SOCKET s = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (s == INVALID_SOCKET) return 1;
    g_udp_sock = s;

    BOOL reuse = TRUE;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, (const char *)&reuse, sizeof(reuse));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons(MB_UDP_PORT);

    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) == SOCKET_ERROR) {
        closesocket(s);
        g_udp_sock = INVALID_SOCKET;
        return 1;
    }

    uint8_t buf[128];
    char reply_ip[16];
    char reply[64];

    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        struct sockaddr_in remote;
        int remote_len = sizeof(remote);
        int n = recvfrom(s, (char *)buf, sizeof(buf), 0, (struct sockaddr *)&remote, &remote_len);
        if (n <= 0) {
            if (InterlockedCompareExchange(&g_running, 1, 1) == 0) break;
            continue;
        }
        if (!mb_is_discover_request(buf, (size_t)n)) continue;
        if (classify_peer(&remote, reply_ip) == MB_PEER_REJECT) continue;

        int rlen = snprintf(reply, sizeof(reply), "%s%s:%d", MB_DISCOVER_PREFIX, reply_ip, MB_TCP_PORT);
        if (rlen > 0 && rlen < (int)sizeof(reply)) {
            sendto(s, reply, rlen, 0, (struct sockaddr *)&remote, remote_len);
        }
    }

    closesocket(s);
    g_udp_sock = INVALID_SOCKET;
    return 0;
}

static DWORD WINAPI tcp_server_thread(LPVOID param) {
    (void)param;
    SOCKET ls = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (ls == INVALID_SOCKET) return 1;
    g_tcp_listen = ls;

    BOOL reuse = TRUE;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, (const char *)&reuse, sizeof(reuse));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons(MB_TCP_PORT);

    if (bind(ls, (struct sockaddr *)&addr, sizeof(addr)) == SOCKET_ERROR ||
        listen(ls, 4) == SOCKET_ERROR) {
        closesocket(ls);
        g_tcp_listen = INVALID_SOCKET;
        if (g_stop_event) SetEvent(g_stop_event);
        return 1;
    }

    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        struct sockaddr_in peer;
        int peer_len = sizeof(peer);
        SOCKET c = accept(ls, (struct sockaddr *)&peer, &peer_len);
        if (c == INVALID_SOCKET) {
            if (InterlockedCompareExchange(&g_running, 1, 1) == 0) break;
            continue;
        }
        mb_peer_t kind = classify_peer(&peer, NULL);
        if (kind == MB_PEER_TRUSTED) {
            start_client(c, client_thread);
        } else if (kind == MB_PEER_NEEDS_PIN && InterlockedIncrement(&g_pending_auth) <= MB_MAX_PENDING) {
            start_client(c, wifi_client_thread);
        } else {
            if (kind == MB_PEER_NEEDS_PIN) InterlockedDecrement(&g_pending_auth);
            closesocket(c);
        }
    }

    closesocket(ls);
    g_tcp_listen = INVALID_SOCKET;
    return 0;
}

static int file_exists_w(const WCHAR *path) {
    DWORD attrs = GetFileAttributesW(path);
    return attrs != INVALID_FILE_ATTRIBUTES && !(attrs & FILE_ATTRIBUTE_DIRECTORY);
}

static int find_adb_path(WCHAR out[MAX_PATH]) {
    WCHAR exe_path[MAX_PATH];
    DWORD n = GetModuleFileNameW(NULL, exe_path, MAX_PATH);
    if (n > 0 && n < MAX_PATH) {
        WCHAR *slash = wcsrchr(exe_path, L'\\');
        if (slash) {
            *(slash + 1) = L'\0';
            if (wcslen(exe_path) + wcslen(L"adb.exe") < MAX_PATH) {
                wcscpy(out, exe_path);
                wcscat(out, L"adb.exe");
                if (file_exists_w(out)) return 1;
            }
        }
    }

    if (SearchPathW(NULL, L"adb.exe", NULL, MAX_PATH, out, NULL) > 0) {
        return 1;
    }

    WCHAR local_app[MAX_PATH];
    if (GetEnvironmentVariableW(L"LOCALAPPDATA", local_app, MAX_PATH) > 0) {
        const WCHAR *suffix = L"\\Android\\Sdk\\platform-tools\\adb.exe";
        if (wcslen(local_app) + wcslen(suffix) < MAX_PATH) {
            wcscpy(out, local_app);
            wcscat(out, suffix);
            if (file_exists_w(out)) return 1;
        }
    }
    return 0;
}

static void run_adb_reverse_silent(const WCHAR *adb_path) {
    static const WCHAR suffix[] = L"\" reverse tcp:5000 tcp:5000";
    WCHAR cmd[MAX_PATH + 64];
    if (wcslen(adb_path) + wcslen(suffix) + 2 >= sizeof(cmd) / sizeof(cmd[0])) return;
    wcscpy(cmd, L"\"");
    wcscat(cmd, adb_path);
    wcscat(cmd, suffix);

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    memset(&si, 0, sizeof(si));
    memset(&pi, 0, sizeof(pi));
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE;

    if (!CreateProcessW(
            adb_path,
            cmd,
            NULL,
            NULL,
            FALSE,
            CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS,
            NULL,
            NULL,
            &si,
            &pi)) {
        return;
    }

    HANDLE wait_handles[2] = { pi.hProcess, g_stop_event };
    DWORD wait_res = WaitForMultipleObjects(g_stop_event ? 2 : 1, wait_handles, FALSE, 4000);
    if (wait_res == WAIT_TIMEOUT || wait_res == WAIT_OBJECT_0 + 1) {
        TerminateProcess(pi.hProcess, 1);
    }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
}

static DWORD WINAPI adb_watcher_thread(LPVOID param) {
    (void)param;
    HANDLE handles[2] = { g_stop_event, g_adb_event };
    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        WCHAR adb_path[MAX_PATH];
        if (find_adb_path(adb_path)) {
            run_adb_reverse_silent(adb_path);
        }
        DWORD res = WaitForMultipleObjects(2, handles, FALSE, INFINITE);
        if (res == WAIT_OBJECT_0 || res == WAIT_FAILED) break;
    }
    return 0;
}

static void load_settings(void) {
    HKEY key;
    DWORD wifi = 0, size = sizeof(wifi), pin = 0, pin_size = sizeof(pin);
    if (RegCreateKeyExW(HKEY_CURRENT_USER, MB_REG_KEY, 0, NULL, 0, KEY_READ | KEY_WRITE, NULL, &key, NULL) != ERROR_SUCCESS) {
        key = NULL;
    }
    if (key) RegQueryValueExW(key, L"WiFi", NULL, NULL, (BYTE *)&wifi, &size);
    if (!key || RegQueryValueExW(key, L"Pin", NULL, NULL, (BYTE *)&pin, &pin_size) != ERROR_SUCCESS) {
        HCRYPTPROV rng;
        if (CryptAcquireContextW(&rng, NULL, NULL, PROV_RSA_FULL, CRYPT_VERIFYCONTEXT)) {
            if (!CryptGenRandom(rng, sizeof(pin), (BYTE *)&pin)) pin = 0;
            CryptReleaseContext(rng, 0);
        }
        if (pin == 0) wifi = 0; /* no secure randomness: keep Wi-Fi off */
        else if (key) RegSetValueExW(key, L"Pin", 0, REG_DWORD, (const BYTE *)&pin, sizeof(pin));
    }
    if (key) RegCloseKey(key);
    snprintf(g_pin, sizeof(g_pin), "%06u", (unsigned)(pin % 1000000u));
    InterlockedExchange(&g_wifi_enabled, wifi != 0 && pin != 0);
}

static void set_wifi(int enabled) {
    HKEY key;
    DWORD value = enabled ? 1 : 0;
    InterlockedExchange(&g_wifi_enabled, (LONG)value);
    if (RegOpenKeyExW(HKEY_CURRENT_USER, MB_REG_KEY, 0, KEY_WRITE, &key) == ERROR_SUCCESS) {
        RegSetValueExW(key, L"WiFi", 0, REG_DWORD, (const BYTE *)&value, sizeof(value));
        RegCloseKey(key);
    }
    if (!enabled) { /* drop whoever is connected, so "off" means off now */
        EnterCriticalSection(&g_client_cs);
        if (g_active_sock != INVALID_SOCKET) shutdown(g_active_sock, SD_BOTH);
        LeaveCriticalSection(&g_client_cs);
    }
}

static void add_tray_icon(HWND hwnd) {
    NOTIFYICONDATAW nid;
    memset(&nid, 0, sizeof(nid));
    nid.cbSize = sizeof(nid);
    nid.hWnd = hwnd;
    nid.uID = 1;
    nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    nid.uCallbackMessage = MB_WM_TRAY;
    nid.hIcon = LoadIconW(GetModuleHandleW(NULL), MAKEINTRESOURCEW(1));
    wcscpy(nid.szTip, L"MouseBridge receiver");
    Shell_NotifyIconW(NIM_ADD, &nid);
}

static void remove_tray_icon(HWND hwnd) {
    NOTIFYICONDATAW nid;
    memset(&nid, 0, sizeof(nid));
    nid.cbSize = sizeof(nid);
    nid.hWnd = hwnd;
    nid.uID = 1;
    Shell_NotifyIconW(NIM_DELETE, &nid);
}

static void show_tray_menu(HWND hwnd) {
    HMENU menu = CreatePopupMenu();
    if (!menu) return;
    int wifi = InterlockedCompareExchange(&g_wifi_enabled, 0, 0) != 0;
    WCHAR pin_line[40] = L"Wi-Fi PIN: ";
    size_t at = wcslen(pin_line);
    for (int i = 0; i < MB_PIN_LEN; ++i) pin_line[at + i] = (WCHAR)g_pin[i];
    pin_line[at + MB_PIN_LEN] = L'\0';

    AppendMenuW(menu, MF_STRING | (wifi ? MF_CHECKED : 0), MB_MENU_WIFI, L"Allow Wi-Fi");
    if (wifi) AppendMenuW(menu, MF_STRING | MF_GRAYED, 0, pin_line);
    AppendMenuW(menu, MF_SEPARATOR, 0, NULL);
    AppendMenuW(menu, MF_STRING, MB_MENU_EXIT, L"Exit");

    POINT p;
    GetCursorPos(&p);
    SetForegroundWindow(hwnd);
    int choice = (int)TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, p.x, p.y, 0, hwnd, NULL);
    DestroyMenu(menu);
    if (choice == MB_MENU_WIFI) set_wifi(!wifi);
    else if (choice == MB_MENU_EXIT && g_stop_event) SetEvent(g_stop_event);
}

static LRESULT CALLBACK hidden_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == g_taskbar_created && g_taskbar_created != 0) { /* Explorer restarted */
        add_tray_icon(hwnd);
        return 0;
    }
    switch (msg) {
    case MB_WM_TRAY:
        if (lParam == WM_RBUTTONUP || lParam == WM_LBUTTONUP) show_tray_menu(hwnd);
        return 0;
    case WM_DEVICECHANGE:
        if (wParam == DBT_DEVICEARRIVAL || wParam == DBT_DEVNODES_CHANGED) {
            SetTimer(hwnd, MB_ADB_TIMER_ID, MB_ADB_DEBOUNCE_MS, NULL);
        }
        return TRUE;
    case WM_TIMER:
        if (wParam == MB_ADB_TIMER_ID) {
            KillTimer(hwnd, MB_ADB_TIMER_ID);
            if (g_adb_event) SetEvent(g_adb_event);
        }
        return 0;
    case WM_DESTROY:
        PostQuitMessage(0);
        return 0;
    default:
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }
}

static int has_flag(const char *cmd, const char *flag) {
    return cmd && mb_ascii_contains_ci(cmd, flag);
}

static void shutdown_sockets(void) {
    InterlockedExchange(&g_running, 0);

    EnterCriticalSection(&g_client_cs);
    SOCKET active = g_active_sock;
    apply_buttons_locked(0);
    g_active_sock = INVALID_SOCKET;
    LeaveCriticalSection(&g_client_cs);

    if (active != INVALID_SOCKET) {
        shutdown(active, SD_BOTH);
        closesocket(active);
    }
    if (g_tcp_listen != INVALID_SOCKET) closesocket(g_tcp_listen);
    if (g_udp_sock != INVALID_SOCKET) closesocket(g_udp_sock);
    if (g_bt_listen != INVALID_SOCKET) closesocket(g_bt_listen);
}

int WINAPI WinMain(HINSTANCE hInst, HINSTANCE hPrev, LPSTR lpCmdLine, int nCmdShow) {
    (void)hPrev;
    (void)nCmdShow;

    if (has_flag(lpCmdLine, "--stop")) {
        HANDLE ev = OpenEventW(EVENT_MODIFY_STATE, FALSE, MB_STOP_EVENT_NAME);
        if (ev) {
            SetEvent(ev);
            CloseHandle(ev);
        }
        return 0;
    }

    HANDLE mutex = CreateMutexW(NULL, TRUE, MB_MUTEX_NAME);
    if (!mutex) return 1;
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        CloseHandle(mutex);
        return 0;
    }

    enable_dpi_awareness();
    InitializeCriticalSection(&g_client_cs);

    g_stop_event = CreateEventW(NULL, TRUE, FALSE, MB_STOP_EVENT_NAME);
    g_adb_event = CreateEventW(NULL, FALSE, FALSE, NULL);
    if (!g_stop_event || !g_adb_event) {
        if (g_adb_event) CloseHandle(g_adb_event);
        if (g_stop_event) CloseHandle(g_stop_event);
        DeleteCriticalSection(&g_client_cs);
        CloseHandle(mutex);
        return 1;
    }

    WSADATA wsa;
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        CloseHandle(g_adb_event);
        CloseHandle(g_stop_event);
        DeleteCriticalSection(&g_client_cs);
        CloseHandle(mutex);
        return 1;
    }

    WNDCLASSW wc;
    memset(&wc, 0, sizeof(wc));
    wc.lpfnWndProc = hidden_wnd_proc;
    wc.hInstance = hInst;
    wc.lpszClassName = MB_WINDOW_CLASS;
    RegisterClassW(&wc);
    load_settings();
    g_taskbar_created = RegisterWindowMessageW(L"TaskbarCreated");
    /* A hidden top-level window: message-only windows never get device-change broadcasts. */
    g_msg_hwnd = CreateWindowExW(0, MB_WINDOW_CLASS, L"", WS_POPUP, 0, 0, 0, 0, NULL, NULL, hInst, NULL);
    if (g_msg_hwnd) add_tray_icon(g_msg_hwnd);

    HANDLE th_tcp = CreateThread(NULL, 65536, tcp_server_thread, NULL, 0, NULL);
    HANDLE th_udp = CreateThread(NULL, 65536, udp_discovery_thread, NULL, 0, NULL);
    HANDLE th_adb = CreateThread(NULL, 65536, adb_watcher_thread, NULL, 0, NULL);
    HANDLE th_bt = CreateThread(NULL, 65536, bluetooth_server_thread, NULL, 0, NULL);

    /* Wait for either stop event or window messages (USB device arrival). */
    MSG msg;
    while (InterlockedCompareExchange(&g_running, 1, 1) != 0) {
        DWORD wr = MsgWaitForMultipleObjects(1, &g_stop_event, FALSE, INFINITE, QS_ALLINPUT);
        if (wr == WAIT_OBJECT_0 || wr == WAIT_FAILED) break;
        while (PeekMessageW(&msg, NULL, 0, 0, PM_REMOVE)) {
            if (msg.message == WM_QUIT) {
                InterlockedExchange(&g_running, 0);
                break;
            }
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }

    shutdown_sockets();

    HANDLE threads[4];
    DWORD tcount = 0;
    if (th_tcp) threads[tcount++] = th_tcp;
    if (th_udp) threads[tcount++] = th_udp;
    if (th_adb) threads[tcount++] = th_adb;
    if (th_bt) threads[tcount++] = th_bt;
    if (tcount > 0) {
        WaitForMultipleObjects(tcount, threads, TRUE, 3000);
        for (DWORD i = 0; i < tcount; ++i) CloseHandle(threads[i]);
    }

    if (g_msg_hwnd) {
        remove_tray_icon(g_msg_hwnd);
        DestroyWindow(g_msg_hwnd);
    }
    WSACleanup();
    CloseHandle(g_adb_event);
    CloseHandle(g_stop_event);
    DeleteCriticalSection(&g_client_cs);
    ReleaseMutex(mutex);
    CloseHandle(mutex);
    return 0;
}
