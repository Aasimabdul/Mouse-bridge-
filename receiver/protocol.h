#ifndef MOUSEBRIDGE_PROTOCOL_H
#define MOUSEBRIDGE_PROTOCOL_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>

#define MB_TCP_PORT 5000
#define MB_UDP_PORT 5001
#define MB_PACKET_SIZE 7

#define MB_DISCOVER_REQ "MOUSEBRIDGE_DISCOVER"
#define MB_DISCOVER_PREFIX "MOUSEBRIDGE_HERE:"

#define MB_PKT_PING    0
#define MB_PKT_MOVE    1
#define MB_PKT_BUTTONS 2
#define MB_PKT_WHEEL   3
#define MB_PKT_HWHEEL  4
#define MB_PKT_KEY     5  /* dx = Windows virtual-key code, dy = modifier mask */
#define MB_PKT_CHAR    6  /* dx = one UTF-16 code unit */
#define MB_PKT_AUTH    7  /* Wi-Fi only, first packet: bytes 1-6 = PIN digits */
#define MB_PIN_LEN     6
#define MB_AUTH_OK     'K'

#define MB_MOD_CTRL    (1u << 0)
#define MB_MOD_SHIFT   (1u << 1)
#define MB_MOD_ALT     (1u << 2)
#define MB_MOD_WIN     (1u << 3)

#define MB_BTN_LEFT    (1u << 0)
#define MB_BTN_RIGHT   (1u << 1)
#define MB_BTN_MIDDLE  (1u << 2)
#define MB_BTN_MASK    (MB_BTN_LEFT | MB_BTN_RIGHT | MB_BTN_MIDDLE)

typedef struct mb_packet {
    uint8_t type;
    uint8_t buttons;
    int16_t dx;
    int16_t dy;
    int8_t  wheel;
} mb_packet_t;

static inline uint16_t mb_read_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static inline void mb_decode_packet(const uint8_t raw[MB_PACKET_SIZE], mb_packet_t *out) {
    out->type = raw[0];
    out->buttons = (uint8_t)(raw[1] & MB_BTN_MASK);
    out->dx = (int16_t)mb_read_u16_le(&raw[2]);
    out->dy = (int16_t)mb_read_u16_le(&raw[4]);
    out->wheel = (int8_t)raw[6];
}

typedef struct mb_button_diff {
    uint8_t pressed;
    uint8_t released;
    uint8_t next_state;
} mb_button_diff_t;

static inline mb_button_diff_t mb_diff_buttons(uint8_t prev, uint8_t next) {
    mb_button_diff_t d;
    prev &= MB_BTN_MASK;
    next &= MB_BTN_MASK;
    uint8_t changed = (uint8_t)(prev ^ next);
    d.pressed = (uint8_t)(changed & next);
    d.released = (uint8_t)(changed & prev);
    d.next_state = next;
    return d;
}

static inline int mb_is_loopback_ipv4_host(uint32_t ip_host_order) {
    return (ip_host_order >> 24) == 127u;
}

static inline int mb_ipv4_in_subnet_host(uint32_t peer_host, uint32_t iface_host, uint32_t mask_host) {
    if (mask_host == 0) return 0;
    return (peer_host & mask_host) == (iface_host & mask_host);
}

static inline uint32_t mb_prefix_to_mask_host(unsigned prefix_len) {
    if (prefix_len == 0) return 0u;
    if (prefix_len >= 32) return 0xFFFFFFFFu;
    return 0xFFFFFFFFu << (32u - prefix_len);
}

static inline int mb_ascii_contains_ci(const char *haystack, const char *needle) {
    if (!haystack || !needle || !*needle) return 0;
    for (const char *h = haystack; *h; ++h) {
        const char *a = h;
        const char *b = needle;
        while (*a && *b) {
            char ca = *a;
            char cb = *b;
            if (ca >= 'A' && ca <= 'Z') ca = (char)(ca + ('a' - 'A'));
            if (cb >= 'A' && cb <= 'Z') cb = (char)(cb + ('a' - 'A'));
            if (ca != cb) break;
            ++a;
            ++b;
        }
        if (!*b) return 1;
    }
    return 0;
}

static inline int mb_is_usb_adapter_name(const char *name) {
    if (!name || !*name) return 0;
    /* Wired LAN dongles also say "USB"; their peers must never be able to type on this PC. */
    if (mb_ascii_contains_ci(name, "gbe")
        || mb_ascii_contains_ci(name, "gigabit")
        || mb_ascii_contains_ci(name, "10/100")
        || mb_ascii_contains_ci(name, "fast ethernet")) return 0;
    return mb_ascii_contains_ci(name, "rndis")
        || mb_ascii_contains_ci(name, "remote ndis")
        || mb_ascii_contains_ci(name, "usb")
        || mb_ascii_contains_ci(name, "ncm")
        || mb_ascii_contains_ci(name, "ecm")
        || mb_ascii_contains_ci(name, "cdc")
        || mb_ascii_contains_ci(name, "android");
}

static inline int mb_auth_ok(const uint8_t raw[MB_PACKET_SIZE], const char pin[MB_PIN_LEN]) {
    unsigned diff = 0;
    if (raw[0] != MB_PKT_AUTH) return 0;
    for (int i = 0; i < MB_PIN_LEN; ++i) diff |= (unsigned)(raw[1 + i] ^ (uint8_t)pin[i]);
    return diff == 0;
}

static inline int mb_is_discover_request(const uint8_t *data, size_t len) {
    while (len > 0 && (data[len - 1] == '\n' || data[len - 1] == '\r' || data[len - 1] == ' ' || data[len - 1] == '\t' || data[len - 1] == '\0')) {
        --len;
    }
    const size_t expected = sizeof(MB_DISCOVER_REQ) - 1;
    return len == expected && memcmp(data, MB_DISCOVER_REQ, expected) == 0;
}

#endif /* MOUSEBRIDGE_PROTOCOL_H */
