package ipdb

import (
	"bytes"
	"context"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
)

func mmdbString(s string) []byte {
	b := []byte(s)
	if len(b) < 29 {
		return append([]byte{byte((2 << 5) | len(b))}, b...)
	}
	return append([]byte{(2 << 5) | 29, byte(len(b) - 29)}, b...)
}

func mmdbUint16(v uint16) []byte {
	var buf [2]byte
	binary.BigEndian.PutUint16(buf[:], v)
	return append([]byte{(5 << 5) | 2}, buf[:]...)
}

func mmdbUint32(v uint32) []byte {
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], v)
	return append([]byte{(6 << 5) | 4}, buf[:]...)
}

func mmdbMap(pairs ...[]byte) []byte {
	out := []byte{byte((7 << 5) | (len(pairs) / 2))}
	for _, p := range pairs {
		out = append(out, p...)
	}
	return out
}

// buildMinimalMMDB builds a valid MaxMind DB v2 IPv4 file where 0.0.0.0/1 resolves to dataEntry
// and 128.0.0.0/1 is not found.
func buildMinimalMMDB(dataEntry []byte) []byte {
	var buf bytes.Buffer
	// 1 node, 24-bit records (6 bytes total):
	// left (bit 0 -> 0.0.0.0/1): node_count(1) + 16 + offset(0) = 17 (0x000011)
	// right (bit 1 -> 128.0.0.0/1): node_count(1) = not found (0x000001)
	buf.Write([]byte{0x00, 0x00, 0x11, 0x00, 0x00, 0x01})
	// 16-byte data section separator
	buf.Write(make([]byte, 16))
	// data section
	buf.Write(dataEntry)
	// metadata marker
	buf.WriteString("\xab\xcd\xefMaxMind.com")
	// metadata map
	buf.Write(mmdbMap(
		mmdbString("binary_format_major_version"), mmdbUint16(2),
		mmdbString("binary_format_minor_version"), mmdbUint16(0),
		mmdbString("ip_version"), mmdbUint16(4),
		mmdbString("node_count"), mmdbUint32(1),
		mmdbString("record_size"), mmdbUint16(24),
		mmdbString("database_type"), mmdbString("GeoLite2-Test"),
	))
	return buf.Bytes()
}

func TestIPDBManagerLoadDownloadAndLookup(t *testing.T) {
	dir := t.TempDir()
	mgr := NewManager(dir)
	defer mgr.Close()

	// Missing files are ignored gracefully
	if err := mgr.Load(filepath.Join(dir, "missing-city.mmdb"), filepath.Join(dir, "missing-asn.mmdb")); err != nil {
		t.Fatalf("missing files should not error: %v", err)
	}
	if got := mgr.Lookup(netip.MustParseAddr("1.1.1.1")); got != nil {
		t.Fatalf("expected nil lookup without DB, got %+v", got)
	}
	if got := mgr.Lookup(netip.Addr{}); got != nil {
		t.Fatalf("expected nil lookup for invalid addr")
	}

	// Corrupt MMDB is ignored safely
	badFile := filepath.Join(dir, "bad.mmdb")
	_ = os.WriteFile(badFile, []byte("not-a-valid-mmdb"), 0o644)
	_ = mgr.Load(badFile, badFile)

	// Build valid City + ASN MMDB fixtures
	cityData := mmdbMap(
		mmdbString("country"), mmdbMap(
			mmdbString("iso_code"), mmdbString("JP"),
			mmdbString("names"), mmdbMap(mmdbString("en"), mmdbString("Japan")),
		),
		mmdbString("city"), mmdbMap(
			mmdbString("names"), mmdbMap(mmdbString("en"), mmdbString("Tokyo")),
		),
	)
	asnData := mmdbMap(
		mmdbString("autonomous_system_number"), mmdbUint32(13335),
		mmdbString("autonomous_system_organization"), mmdbString("Cloudflare"),
	)

	cityFile := filepath.Join(dir, "city.mmdb")
	asnFile := filepath.Join(dir, "asn.mmdb")
	if err := os.WriteFile(cityFile, buildMinimalMMDB(cityData), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(asnFile, buildMinimalMMDB(asnData), 0o644); err != nil {
		t.Fatal(err)
	}

	if err := mgr.Load(cityFile, asnFile); err != nil {
		t.Fatalf("Load valid MMDBs: %v", err)
	}
	// Reloading replaces existing readers cleanly
	if err := mgr.Load(cityFile, asnFile); err != nil {
		t.Fatalf("Reload valid MMDBs: %v", err)
	}

	// Lookup hit (0.0.0.0/1 -> 1.1.1.1)
	info := mgr.Lookup(netip.MustParseAddr("1.1.1.1"))
	if info == nil || info.CountryISO != "JP" || info.Country != "Japan" || info.City != "Tokyo" || info.ASN != 13335 || info.ASOrg != "Cloudflare" {
		t.Fatalf("unexpected GeoInfo: %+v", info)
	}
	// Lookup miss (128.0.0.0/1 -> 203.0.113.1)
	if miss := mgr.Lookup(netip.MustParseAddr("203.0.113.1")); miss != nil {
		t.Fatalf("expected nil for unmapped IP, got %+v", miss)
	}

	// Close open readers
	mgr.Close()
	if afterClose := mgr.Lookup(netip.MustParseAddr("1.1.1.1")); afterClose != nil {
		t.Fatalf("expected nil after Close, got %+v", afterClose)
	}

	// DownloadFile success & failure branches
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/ok":
			_, _ = w.Write([]byte("mmdb-bytes"))
		case "/drop":
			w.Header().Set("Content-Length", "1000")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("short"))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	dest, err := mgr.DownloadFile(context.Background(), srv.URL+"/ok", "GeoLite2-City.mmdb")
	if err != nil {
		t.Fatalf("DownloadFile ok: %v", err)
	}
	if data, err := os.ReadFile(dest); err != nil || string(data) != "mmdb-bytes" {
		t.Fatalf("downloaded file mismatch: %q err=%v", data, err)
	}
	if _, err := mgr.DownloadFile(context.Background(), srv.URL+"/404", "x.mmdb"); err == nil {
		t.Fatal("expected error on 404")
	}
	if _, err := mgr.DownloadFile(context.Background(), srv.URL+"/drop", "drop.mmdb"); err == nil {
		t.Fatal("expected error on truncated body")
	}
	if _, err := mgr.DownloadFile(context.Background(), "://bad-url", "bad.mmdb"); err == nil {
		t.Fatal("expected error on invalid URL")
	}
	if _, err := mgr.DownloadFile(context.Background(), "http://127.0.0.1:1/unreachable", "u.mmdb"); err == nil {
		t.Fatal("expected error on connection refused")
	}
	// DownloadFile error when destName points inside a non-existent subdir
	if _, err := mgr.DownloadFile(context.Background(), srv.URL+"/ok", "no-such-dir/x.mmdb"); err == nil {
		t.Fatal("expected error when tmp file creation fails")
	}
	// DownloadFile error when dataDir is a regular file (MkdirAll fails)
	fileAsDir := filepath.Join(dir, "regular-file")
	_ = os.WriteFile(fileAsDir, []byte("x"), 0o644)
	badMgr := NewManager(fileAsDir)
	if _, err := badMgr.DownloadFile(context.Background(), srv.URL+"/ok", "x.mmdb"); err == nil {
		t.Fatal("expected MkdirAll error")
	}
}
