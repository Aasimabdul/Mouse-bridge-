//go:build windows

package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

const (
	tcpAddr = ":5000"
	udpAddr = ":5001"
	discover = "MOUSEBRIDGE_DISCOVER"

	packetMove   = 1
	packetButtons = 2
	packetWheel  = 3

	buttonLeft   = 1 << 0
	buttonRight  = 1 << 1
	buttonMiddle = 1 << 2
)

var (
	user32 = syscall.NewLazyDLL("user32.dll")
	procGetCursorPos = user32.NewProc("GetCursorPos")
	procSetCursorPos = user32.NewProc("SetCursorPos")
	procMouseEvent = user32.NewProc("mouse_event")
	procGetSystemMetrics = user32.NewProc("GetSystemMetrics")
	buttonMu sync.Mutex
	previousButtons byte
)

type point struct { X, Y int32 }

func logError(err error) {
	if err == nil { return }
	dir, e := os.UserConfigDir()
	if e != nil { return }
	dir = filepath.Join(dir, "MouseBridge")
	if os.MkdirAll(dir, 0700) != nil { return }
	f, e := os.OpenFile(filepath.Join(dir, "receiver.log"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0600)
	if e != nil { return }
	defer f.Close()
	fmt.Fprintf(f, "%s %v\n", time.Now().Format(time.RFC3339), err)
}

func cursor() (point, bool) {
	var p point
	r, _, _ := procGetCursorPos.Call(uintptr(unsafe.Pointer(&p)))
	return p, r != 0
}

func moveCursor(dx, dy int32) {
	p, ok := cursor()
	if !ok { return }
	width, _, _ := procGetSystemMetrics.Call(0)  // SM_CXSCREEN
	height, _, _ := procGetSystemMetrics.Call(1) // SM_CYSCREEN
	if width == 0 || height == 0 { return }
	x := int64(p.X) + int64(dx)
	y := int64(p.Y) + int64(dy)
	x = int64(math.Max(0, math.Min(float64(width-1), float64(x))))
	y = int64(math.Max(0, math.Min(float64(height-1), float64(y))))
	procSetCursorPos.Call(uintptr(x), uintptr(y))
}

// applyButtons treats byte 1 as the complete current button state, not as a
// click command. Only state transitions emit Windows down/up events.
func applyButtons(next byte) {
	next &= buttonLeft | buttonRight | buttonMiddle
	buttonMu.Lock()
	defer buttonMu.Unlock()
	changed := previousButtons ^ next
	var down, up uintptr
	if changed&buttonLeft != 0 {
		if next&buttonLeft != 0 { down |= 0x0002 } else { up |= 0x0004 }
	}
	if changed&buttonRight != 0 {
		if next&buttonRight != 0 { down |= 0x0008 } else { up |= 0x0010 }
	}
	if changed&buttonMiddle != 0 {
		if next&buttonMiddle != 0 { down |= 0x0020 } else { up |= 0x0040 }
	}
	if down != 0 { procMouseEvent.Call(down, 0, 0, 0, 0) }
	if up != 0 { procMouseEvent.Call(up, 0, 0, 0, 0) }
	previousButtons = next
}

func dispatch(packet []byte) {
	if len(packet) != 7 { return }
	kind := packet[0]
	dx := int32(int16(binary.LittleEndian.Uint16(packet[2:4])))
	dy := int32(int16(binary.LittleEndian.Uint16(packet[4:6])))
	wheel := int8(packet[6])
	switch kind {
	case packetMove:
		moveCursor(dx, dy)
	case packetButtons:
		applyButtons(packet[1])
	case packetWheel:
		if wheel != 0 {
			procMouseEvent.Call(0x0800, 0, 0, uintptr(int32(wheel)*120), 0)
		}
	}
}

func serveClient(c net.Conn) {
	defer c.Close()
	// A dropped phone connection must never leave a mouse button held down.
	defer applyButtons(0)
	if tc, ok := c.(*net.TCPConn); ok { _ = tc.SetNoDelay(true) }
	var packet [7]byte
	for {
		if _, err := io.ReadFull(c, packet[:]); err != nil {
			if err != io.EOF && err != io.ErrUnexpectedEOF { logError(err) }
			return
		}
		dispatch(packet[:])
	}
}

func localIPFor(remote net.Addr) string {
	r, ok := remote.(*net.UDPAddr)
	if !ok { return "" }
	c, err := net.DialUDP("udp", nil, r)
	if err != nil { return "" }
	defer c.Close()
	if a, ok := c.LocalAddr().(*net.UDPAddr); ok { return a.IP.String() }
	return ""
}

func discovery() {
	addr, err := net.ResolveUDPAddr("udp4", udpAddr)
	if err != nil { logError(err); return }
	conn, err := net.ListenUDP("udp4", addr)
	if err != nil { logError(err); return }
	defer conn.Close()
	buf := make([]byte, 64)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil { logError(err); continue }
		if strings.TrimSpace(string(buf[:n])) != discover { continue }
		ip := localIPFor(remote)
		if ip == "" { continue }
		_, err = conn.WriteToUDP([]byte("MOUSEBRIDGE_HERE:"+ip+":5000"), remote)
		if err != nil { logError(err) }
	}
}

func main() {
	go discovery()
	ln, err := net.Listen("tcp", tcpAddr)
	if err != nil { logError(err); os.Exit(1) }
	defer ln.Close()
	for {
		c, err := ln.Accept()
		if err != nil { logError(err); continue }
		go serveClient(c)
	}
}
