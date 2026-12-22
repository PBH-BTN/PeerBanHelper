package nat

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

func buildSTUNXorMappedResp(txID [12]byte, ip [4]byte, port uint16) []byte {
	// 20-byte header + 12-byte XOR-MAPPED-ADDRESS (type 0x0020, len 8)
	buf := make([]byte, 32)
	binary.BigEndian.PutUint16(buf[0:2], 0x0101) // Binding Success Response
	binary.BigEndian.PutUint16(buf[2:4], 12)
	binary.BigEndian.PutUint32(buf[4:8], 0x2112A442)
	copy(buf[8:20], txID[:])
	binary.BigEndian.PutUint16(buf[20:22], 0x0020) // XOR-MAPPED-ADDRESS
	binary.BigEndian.PutUint16(buf[22:24], 8)
	buf[24] = 0
	buf[25] = 0x01 // IPv4
	binary.BigEndian.PutUint16(buf[26:28], port^0x2112)
	cookie := [4]byte{0x21, 0x12, 0xA4, 0x42}
	for i := 0; i < 4; i++ {
		buf[28+i] = ip[i] ^ cookie[i]
	}
	return buf
}

func TestSTUNPacketProbeAndTCPForwarder(t *testing.T) {
	req, txID, err := BuildBindingRequest()
	if err != nil || len(req) != 20 {
		t.Fatalf("BuildBindingRequest: len=%d err=%v", len(req), err)
	}
	resp := buildSTUNXorMappedResp(txID, [4]byte{203, 0, 113, 55}, 51413)
	ap, err := ParseBindingResponse(resp, txID)
	if err != nil || ap.Addr() != netip.MustParseAddr("203.0.113.55") || ap.Port() != 51413 {
		t.Fatalf("ParseBindingResponse: %v err=%v", ap, err)
	}

	// Error paths in ParseBindingResponse
	if _, err := ParseBindingResponse([]byte("short"), txID); err == nil {
		t.Fatal("expected short packet error")
	}
	badTx := resp
	badTxCopy := append([]byte(nil), badTx...)
	badTxCopy[8] ^= 0xff
	if _, err := ParseBindingResponse(badTxCopy, txID); err == nil {
		t.Fatal("expected txID mismatch error")
	}

	// Live local UDP STUN responder
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	go func() {
		buf := make([]byte, 512)
		n, addr, err := pc.ReadFrom(buf)
		if err != nil || n < 20 {
			return
		}
		var rx [12]byte
		copy(rx[:], buf[8:20])
		_, _ = pc.WriteTo(buildSTUNXorMappedResp(rx, [4]byte{198, 51, 100, 77}, 40000), addr)
	}()

	mgr := NewManager(true)
	got, err := mgr.ProbeSTUN(context.Background(), pc.LocalAddr().String())
	if err != nil || got.Addr().String() != "198.51.100.77" || got.Port() != 40000 {
		t.Fatalf("ProbeSTUN: %v err=%v", got, err)
	}
	st := mgr.Status()
	if !st.Enabled || st.PublicAddress != "198.51.100.77:40000" {
		t.Fatalf("Status mismatch: %+v", st)
	}

	// ProbeSTUN failure records LastError
	ctxTimeout, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if _, err := mgr.ProbeSTUN(ctxTimeout, "127.0.0.1:1"); err == nil {
		t.Fatal("expected STUN probe error")
	}
	if mgr.Status().LastError == "" {
		t.Fatal("expected LastError set")
	}

	// TCP Forwarder echo test
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	go func() {
		c, err := echoLn.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		_, _ = io.Copy(c, c)
	}()

	fwdCtx, fwdCancel := context.WithCancel(context.Background())
	defer fwdCancel()
	fwdAddr, err := StartTCPForwarder(fwdCtx, "127.0.0.1:0", echoLn.Addr().String())
	if err != nil {
		t.Fatalf("StartTCPForwarder: %v", err)
	}
	conn, err := net.DialTimeout("tcp", fwdAddr, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = conn.Write([]byte("ping"))
	buf := make([]byte, 4)
	_, err = io.ReadFull(conn, buf)
	_ = conn.Close()
	if err != nil || string(buf) != "ping" {
		t.Fatalf("forwarder echo failed: %q err=%v", buf, err)
	}
}
