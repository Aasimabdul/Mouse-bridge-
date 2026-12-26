#include <assert.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>

#include "protocol.h"

static void test_decode_move(void) {
    uint8_t raw[7] = { 1, 0, 0xF6, 0xFF, 0x10, 0x00, 0 }; /* dx = -10, dy = +16 */
    mb_packet_t pkt;
    mb_decode_packet(raw, &pkt);
    assert(pkt.type == MB_PKT_MOVE);
    assert(pkt.buttons == 0);
    assert(pkt.dx == -10);
    assert(pkt.dy == 16);
    assert(pkt.wheel == 0);
}

static void test_decode_wheel(void) {
    uint8_t raw_down[7] = { 3, 0, 0, 0, 0, 0, 0xFD }; /* -3 */
    mb_packet_t pkt;
    mb_decode_packet(raw_down, &pkt);
    assert(pkt.type == MB_PKT_WHEEL);
    assert(pkt.wheel == -3);

    uint8_t raw_up[7] = { 3, 0, 0, 0, 0, 0, 5 };
    mb_decode_packet(raw_up, &pkt);
    assert(pkt.wheel == 5);
}

static void test_decode_buttons_mask(void) {
    uint8_t raw[7] = { 2, 0xFF, 0, 0, 0, 0, 0 };
    mb_packet_t pkt;
    mb_decode_packet(raw, &pkt);
    assert(pkt.type == MB_PKT_BUTTONS);
    assert(pkt.buttons == MB_BTN_MASK);
}

static void test_diff_buttons(void) {
    mb_button_diff_t d = mb_diff_buttons(0, MB_BTN_LEFT);
    assert(d.pressed == MB_BTN_LEFT);
    assert(d.released == 0);
    assert(d.next_state == MB_BTN_LEFT);

    d = mb_diff_buttons(MB_BTN_LEFT, MB_BTN_LEFT | MB_BTN_RIGHT);
    assert(d.pressed == MB_BTN_RIGHT);
    assert(d.released == 0);
    assert(d.next_state == (MB_BTN_LEFT | MB_BTN_RIGHT));

    d = mb_diff_buttons(MB_BTN_LEFT | MB_BTN_RIGHT, MB_BTN_RIGHT);
    assert(d.pressed == 0);
    assert(d.released == MB_BTN_LEFT);
    assert(d.next_state == MB_BTN_RIGHT);

    d = mb_diff_buttons(MB_BTN_RIGHT | MB_BTN_MIDDLE, 0);
    assert(d.pressed == 0);
    assert(d.released == (MB_BTN_RIGHT | MB_BTN_MIDDLE));
    assert(d.next_state == 0);

    d = mb_diff_buttons(MB_BTN_LEFT, MB_BTN_LEFT);
    assert(d.pressed == 0);
    assert(d.released == 0);
}

static void test_usb_matching(void) {
    assert(mb_is_loopback_ipv4_host(0x7F000001u));
    assert(!mb_is_loopback_ipv4_host(0xC0A82A01u));

    uint32_t mask24 = mb_prefix_to_mask_host(24);
    assert(mask24 == 0xFFFFFF00u);
    assert(mb_ipv4_in_subnet_host(0xC0A82A81u, 0xC0A82A0Au, mask24));
    assert(!mb_ipv4_in_subnet_host(0xC0A80105u, 0xC0A82A0Au, mask24));

    assert(mb_is_usb_adapter_name("Remote NDIS based Internet Sharing Device"));
    assert(mb_is_usb_adapter_name("Android USB Ethernet/RNDIS"));
    assert(mb_is_usb_adapter_name("USB NCM Host Device"));
    assert(!mb_is_usb_adapter_name("Intel(R) Wi-Fi 6 AX201"));
    assert(!mb_is_usb_adapter_name("Realtek PCIe GbE Family Controller"));
}

static void test_discover_request(void) {
    const uint8_t ok1[] = "MOUSEBRIDGE_DISCOVER";
    const uint8_t ok2[] = "MOUSEBRIDGE_DISCOVER\r\n";
    const uint8_t bad1[] = "MOUSEBRIDGE_DISCOVER_EXTRA";
    const uint8_t bad2[] = "HELLO";
    assert(mb_is_discover_request(ok1, sizeof(ok1) - 1));
    assert(mb_is_discover_request(ok2, sizeof(ok2) - 1));
    assert(!mb_is_discover_request(bad1, sizeof(bad1) - 1));
    assert(!mb_is_discover_request(bad2, sizeof(bad2) - 1));
}

int main(void) {
    test_decode_move();
    test_decode_wheel();
    test_decode_buttons_mask();
    test_diff_buttons();
    test_usb_matching();
    test_discover_request();
    printf("All protocol unit tests passed.\n");
    return 0;
}
