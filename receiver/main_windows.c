/*
 * MouseBridge USB Receiver for Windows
 *
 * Tiny, invisible (no console window), low-RAM Win32 background server.
 * Transport scope: USB only (ADB reverse over loopback 127.0.0.1 and
 * USB tethering RNDIS/NCM/CDC/ECM adapters). Wi-Fi and Bluetooth are
 * intentionally rejected until later phases.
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
#include <iphlpapi.h>
#include <windows.h>
#include <dbt.h>
#include <mstcpip.h>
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

static size_t collect_usb_ifaces(usb_iface_t out[MB_MAX_USB_IFACES]) {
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
        if (a->IfType == IF_TYPE_IEEE80211 || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;

        char desc[256];
        char friendly[256];
        wide_to_ascii(a->Description, desc, sizeof(desc));
        wide_to_ascii(a->FriendlyName, friendly, sizeof(friendly));
        if (!mb_is_usb_adapter_name(desc) && !mb_is_usb_adapter_name(friendly)) continue;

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

static int resolve_allowed_usb_reply_ip(const struct sockaddr_in *peer, char out_ip[16]) {
    if (!peer || peer->sin_family != AF_INET) return 0;
    uint32_t peer_host = ntohl(peer->sin_addr.s_addr);
    if (mb_is_loopback_ipv4_host(peer_host)) {
        if (out_ip) strcpy(out_ip, "127.0.0.1");
        return 1;
    }

    usb_iface_t ifaces[MB_MAX_USB_IFACES];
    size_t n = collect_usb_ifaces(ifaces);
    for (size_t i = 0; i < n; ++i) {
        if (mb_ipv4_in_subnet_host(peer_host, ifaces[i].ip_host, ifaces[i].mask_host)) {
            if (out_ip) strcpy(out_ip, ifaces[i].ip_str);
            return 1;
        }
    }
    return 0;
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

static DWORD WINAPI client_thread(LPVOID param) {
    SOCKET s = (SOCKET)(uintptr_t)param;
    configure_tcp_client(s);

    EnterCriticalSection(&g_client_cs);
    SOCKET prev = g_active_sock;
    g_active_sock = s;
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
        if (!resolve_allowed_usb_reply_ip(&remote, reply_ip)) continue;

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
        /* Strict USB-only gate: reject Wi-Fi/LAN/external peers immediately. */
        if (!resolve_allowed_usb_reply_ip(&peer, NULL)) {
            closesocket(c);
            continue;
        }
        HANDLE th = CreateThread(NULL, 65536, client_thread, (LPVOID)(uintptr_t)c, 0, NULL);
        if (th) {
            CloseHandle(th);
        } else {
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

static LRESULT CALLBACK hidden_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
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
    g_msg_hwnd = CreateWindowExW(0, MB_WINDOW_CLASS, L"", 0, 0, 0, 0, 0, HWND_MESSAGE, NULL, hInst, NULL);

    HANDLE th_tcp = CreateThread(NULL, 65536, tcp_server_thread, NULL, 0, NULL);
    HANDLE th_udp = CreateThread(NULL, 65536, udp_discovery_thread, NULL, 0, NULL);
    HANDLE th_adb = CreateThread(NULL, 65536, adb_watcher_thread, NULL, 0, NULL);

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

    HANDLE threads[3];
    DWORD tcount = 0;
    if (th_tcp) threads[tcount++] = th_tcp;
    if (th_udp) threads[tcount++] = th_udp;
    if (th_adb) threads[tcount++] = th_adb;
    if (tcount > 0) {
        WaitForMultipleObjects(tcount, threads, TRUE, 3000);
        for (DWORD i = 0; i < tcount; ++i) CloseHandle(threads[i]);
    }

    if (g_msg_hwnd) DestroyWindow(g_msg_hwnd);
    WSACleanup();
    CloseHandle(g_adb_event);
    CloseHandle(g_stop_event);
    DeleteCriticalSection(&g_client_cs);
    ReleaseMutex(mutex);
    CloseHandle(mutex);
    return 0;
}
