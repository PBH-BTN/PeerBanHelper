package nat

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"time"
)

const (
	stunBindingRequest  uint16 = 0x0001
	stunBindingResponse uint16 = 0x0101
	stunMagicCookie     uint32 = 0x2112A442
	attrMappedAddress   uint16 = 0x0001
	attrXORMappedAddr   uint16 = 0x0020
)

type Status struct {
	Enabled       bool      `json:"enabled"`
	NATType       string    `json:"natType"`
	PublicAddress string    `json:"publicAddress,omitempty"`
	LastProbeAt   time.Time `json:"lastProbeAt,omitempty"`
	LastError     string    `json:"lastError,omitempty"`
}

// Manager provides RFC 5389 STUN probing and lightweight TCP forwarding for AutoSTUN.
type Manager struct {
	mu     sync.RWMutex
	status Status
}

func NewManager(enabled bool) *Manager {
	return &Manager{
		status: Status{
			Enabled: enabled,
			NATType: "UNKNOWN",
		},
	}
}

func (m *Manager) Status() Status {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.status
}

// BuildBindingRequest encodes a 20-byte RFC 5389 STUN Binding Request.
func BuildBindingRequest() ([]byte, [12]byte, error) {
	var txID [12]byte
	if _, err := rand.Read(txID[:]); err != nil {
		return nil, txID, err
	}
	pkt := make([]byte, 20)
	binary.BigEndian.PutUint16(pkt[0:2], stunBindingRequest)
	binary.BigEndian.PutUint16(pkt[2:4], 0)
	binary.BigEndian.PutUint32(pkt[4:8], stunMagicCookie)
	copy(pkt[8:20], txID[:])
	return pkt, txID, nil
}

// ParseBindingResponse extracts the reflexive public IP:port from a STUN Binding Response.
func ParseBindingResponse(pkt []byte, expectedTxID [12]byte) (netip.AddrPort, error) {
	if len(pkt) < 20 {
		return netip.AddrPort{}, fmt.Errorf("stun packet too short: %d", len(pkt))
	}
	msgType := binary.BigEndian.Uint16(pkt[0:2])
	if msgType != stunBindingResponse {
		return netip.AddrPort{}, fmt.Errorf("unexpected stun msg type: 0x%04x", msgType)
	}
	if binary.BigEndian.Uint32(pkt[4:8]) != stunMagicCookie {
		return netip.AddrPort{}, fmt.Errorf("invalid stun magic cookie")
	}
	for i := 0; i < 12; i++ {
		if pkt[8+i] != expectedTxID[i] {
			return netip.AddrPort{}, fmt.Errorf("stun transaction ID mismatch")
		}
	}
	msgLen := int(binary.BigEndian.Uint16(pkt[2:4]))
	if 20+msgLen > len(pkt) {
		msgLen = len(pkt) - 20
	}
	offset := 20
	end := 20 + msgLen
	for offset+4 <= end {
		attrType := binary.BigEndian.Uint16(pkt[offset : offset+2])
		attrLen := int(binary.BigEndian.Uint16(pkt[offset+2 : offset+4]))
		offset += 4
		if offset+attrLen > end {
			break
		}
		val := pkt[offset : offset+attrLen]
		if (attrType == attrXORMappedAddr || attrType == attrMappedAddress) && len(val) >= 8 {
			family := val[1]
			port := binary.BigEndian.Uint16(val[2:4])
			if attrType == attrXORMappedAddr {
				port ^= uint16(stunMagicCookie >> 16)
			}
			if family == 0x01 && len(val) >= 8 { // IPv4
				var ip [4]byte
				copy(ip[:], val[4:8])
				if attrType == attrXORMappedAddr {
					cookieBytes := make([]byte, 4)
					binary.BigEndian.PutUint32(cookieBytes, stunMagicCookie)
					for i := 0; i < 4; i++ {
						ip[i] ^= cookieBytes[i]
					}
				}
				return netip.AddrPortFrom(netip.AddrFrom4(ip), port), nil
			}
		}
		// Attributes are padded to 4-byte boundaries
		offset += (attrLen + 3) &^ 3
	}
	return netip.AddrPort{}, fmt.Errorf("no mapped address attribute in stun response")
}

// ProbeSTUN sends a UDP STUN Binding Request to stunServer (e.g. "stun.l.google.com:19302").
func (m *Manager) ProbeSTUN(ctx context.Context, stunServer string) (netip.AddrPort, error) {
	pkt, txID, err := BuildBindingRequest()
	if err != nil {
		return netip.AddrPort{}, err
	}
	d := net.Dialer{Timeout: 5 * time.Second}
	conn, err := d.DialContext(ctx, "udp4", stunServer)
	if err != nil {
		m.recordError(err)
		return netip.AddrPort{}, err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write(pkt); err != nil {
		m.recordError(err)
		return netip.AddrPort{}, err
	}
	buf := make([]byte, 1024)
	n, err := conn.Read(buf)
	if err != nil {
		m.recordError(err)
		return netip.AddrPort{}, err
	}
	mapped, err := ParseBindingResponse(buf[:n], txID)
	if err != nil {
		m.recordError(err)
		return netip.AddrPort{}, err
	}
	m.mu.Lock()
	m.status.NATType = "CONE_OR_OPEN"
	m.status.PublicAddress = mapped.String()
	m.status.LastProbeAt = time.Now()
	m.status.LastError = ""
	m.mu.Unlock()
	return mapped, nil
}

func (m *Manager) recordError(err error) {
	m.mu.Lock()
	m.status.LastError = err.Error()
	m.status.LastProbeAt = time.Now()
	m.mu.Unlock()
}

// StartTCPForwarder forwards TCP connections from listenAddr to targetAddr until ctx cancels.
func StartTCPForwarder(ctx context.Context, listenAddr, targetAddr string) (string, error) {
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return "", err
	}
	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	go func() {
		for {
			src, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				dst, err := net.DialTimeout("tcp", targetAddr, 5*time.Second)
				if err != nil {
					return
				}
				defer dst.Close()
				go func() { _, _ = io.Copy(dst, c) }()
				_, _ = io.Copy(c, dst)
			}(src)
		}
	}()
	return ln.Addr().String(), nil
}
