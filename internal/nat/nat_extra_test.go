package nat

import (
	"context"
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func TestNATParseAndErrorPaths(t *testing.T) {
	var txID [12]byte
	for i := range txID {
		txID[i] = byte(i + 1)
	}

	// 1. Unexpected msg type
	pkt := make([]byte, 20)
	binary.BigEndian.PutUint16(pkt[0:2], 0x9999)
	if _, err := ParseBindingResponse(pkt, txID); err == nil {
		t.Fatal("expected error on bad msg type")
	}

	// 2. Invalid magic cookie
	binary.BigEndian.PutUint16(pkt[0:2], stunBindingResponse)
	binary.BigEndian.PutUint32(pkt[4:8], 0xDEADBEEF)
	if _, err := ParseBindingResponse(pkt, txID); err == nil {
		t.Fatal("expected error on bad magic cookie")
	}

	// 3. Valid header, msgLen > len(pkt)-20, truncated attribute, no mapped attr
	binary.BigEndian.PutUint32(pkt[4:8], stunMagicCookie)
	copy(pkt[8:20], txID[:])
	binary.BigEndian.PutUint16(pkt[2:4], 100) // exceeds packet length
	pkt = append(pkt, 0x00, 0x99, 0x00, 0x50) // attrLen=80 truncated
	if _, err := ParseBindingResponse(pkt, txID); err == nil {
		t.Fatal("expected error on missing mapped attr")
	}

	// 4. Unknown attribute with padding followed by MAPPED-ADDRESS (non-XOR)
	resp := make([]byte, 20)
	binary.BigEndian.PutUint16(resp[0:2], stunBindingResponse)
	binary.BigEndian.PutUint32(resp[4:8], stunMagicCookie)
	copy(resp[8:20], txID[:])
	// Unknown attr: type 0x8022, len 3 + 1 pad byte = 8 bytes
	resp = append(resp, 0x80, 0x22, 0x00, 0x03, 'a', 'b', 'c', 0x00)
	// MAPPED-ADDRESS: type 0x0001, len 8, family=0x01, port=12345, ip=203.0.113.42
	mappedAttr := []byte{0x00, 0x01, 0x00, 0x08, 0x00, 0x01, 0x30, 0x39, 203, 0, 113, 42}
	resp = append(resp, mappedAttr...)
	binary.BigEndian.PutUint16(resp[2:4], uint16(len(resp)-20))

	got, err := ParseBindingResponse(resp, txID)
	if err != nil || got.String() != "203.0.113.42:12345" {
		t.Fatalf("MAPPED-ADDRESS parse failed: %v err=%v", got, err)
	}

	// 5. ProbeSTUN dial error (invalid address) & parse error (server replies garbage)
	mgr := NewManager(true)
	if _, err := mgr.ProbeSTUN(context.Background(), "invalid-host-without-port"); err == nil {
		t.Fatal("expected dial error")
	}

	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	go func() {
		buf := make([]byte, 64)
		_, addr, err := pc.ReadFrom(buf)
		if err == nil {
			_, _ = pc.WriteTo([]byte("garbage"), addr)
		}
	}()
	if _, err := mgr.ProbeSTUN(context.Background(), pc.LocalAddr().String()); err == nil {
		t.Fatal("expected parse error on garbage STUN reply")
	}

	// 6. StartTCPForwarder listen error + unreachable target
	if _, err := StartTCPForwarder(context.Background(), "256.256.256.256:99999", "127.0.0.1:1"); err == nil {
		t.Fatal("expected listen error")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	fwdAddr, err := StartTCPForwarder(ctx, "127.0.0.1:0", "127.0.0.1:1")
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialTimeout("tcp", fwdAddr, time.Second)
	if err == nil {
		_ = conn.Close()
	}
	time.Sleep(30 * time.Millisecond)
}
