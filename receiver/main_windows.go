//go:build windows

package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

const (
	tcpAddr = ":5000"
	udpAddr = ":5001"
	discover = "MOUSEBRIDGE_DISCOVER"
)

var (
	user32 = syscall.NewLazyDLL("user32.dll")
	procGetCursorPos = user32.NewProc("GetCursorPos")
	procSetCursorPos = user32.NewProc("SetCursorPos")
	procMouseEvent = user32.NewProc("mouse_event")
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

func dispatch(packet []byte) {
	if len(packet) != 7 { return }
	kind, buttons := packet[0], packet[1]
	dx := int32(int16(binary.LittleEndian.Uint16(packet[2:4])))
	dy := int32(int16(binary.LittleEndian.Uint16(packet[4:6])))
	wheel := int8(packet[6])
	switch kind {
	case 1:
		if p, ok := cursor(); ok {
			procSetCursorPos.Call(uintptr(p.X+dx), uintptr(p.Y+dy))
		}
	case 2:
		var flags uintptr
		if buttons&1 != 0 { flags |= 0x0002 }
		if buttons&2 != 0 { flags |= 0x0008 }
		if buttons&4 != 0 { flags |= 0x0020 }
		if flags != 0 { procMouseEvent.Call(flags, 0, 0, 0, 0) }
		// Button packets use a transition mask: bit 7 means release.
		if buttons&0x80 != 0 {
			release := uintptr(0)
			if buttons&1 != 0 { release |= 0x0004 }
			if buttons&2 != 0 { release |= 0x0010 }
			if buttons&4 != 0 { release |= 0x0040 }
			if release != 0 { procMouseEvent.Call(release, 0, 0, 0, 0) }
		}
	case 3:
		procMouseEvent.Call(0x0800, 0, 0, uintptr(int32(wheel)*120), 0)
	}
}

func serveClient(c net.Conn) {
	defer c.Close()
	if tc, ok := c.(*net.TCPConn); ok { _ = tc.SetNoDelay(true) }
	var packet [7]byte
	for {
		if _, err := io.ReadFull(c, packet[:]); err != nil { if err != io.EOF { logError(err) }; return }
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
