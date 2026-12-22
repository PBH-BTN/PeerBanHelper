package ipdb

import (
	"net/netip"
	"os"
	"path/filepath"
	"testing"
)

func TestGeoCNNilAndInvalidOpen(t *testing.T) {
	var g *GeoCN
	if _, ok := g.Lookup(netip.MustParseAddr("1.1.1.1")); ok {
		t.Fatal("nil GeoCN should return false")
	}
	if err := g.Close(); err != nil {
		t.Fatalf("nil Close: %v", err)
	}
	if _, err := OpenGeoCN("/nonexistent/geocn.mmdb"); err == nil {
		t.Fatal("expected error opening missing geocn.mmdb")
	}
}

func TestGeoCNLookupValidMMDB(t *testing.T) {
	entry := mmdbMap(
		mmdbString("isp"), mmdbString("China Telecom"),
		mmdbString("net"), mmdbString("宽带"),
		mmdbString("province"), mmdbString("Guangdong"),
		mmdbString("provinceCode"), mmdbUint32(440000),
		mmdbString("city"), mmdbString("Shenzhen"),
		mmdbString("cityCode"), mmdbUint32(440300),
		mmdbString("districts"), mmdbString("Nanshan"),
		mmdbString("districtsCode"), mmdbUint32(440305),
	)
	p := filepath.Join(t.TempDir(), "GeoCN.mmdb")
	if err := os.WriteFile(p, buildMinimalMMDB(entry), 0o644); err != nil {
		t.Fatalf("write mmdb: %v", err)
	}
	g, err := OpenGeoCN(p)
	if err != nil {
		t.Fatalf("OpenGeoCN: %v", err)
	}
	defer g.Close()

	info, ok := g.Lookup(netip.MustParseAddr("114.114.114.114"))
	if !ok || info.ISP != "China Telecom" || info.City != "Shenzhen" {
		t.Fatalf("unexpected GeoCN lookup: %+v ok=%v", info, ok)
	}
	if _, ok2 := g.Lookup(netip.Addr{}); ok2 {
		t.Fatalf("expected false for invalid addr")
	}
}

func TestManagerLoadGeoCNAndLookup(t *testing.T) {
	mgr := NewManager(t.TempDir())
	if err := mgr.LoadGeoCN(""); err != nil {
		t.Fatalf("empty LoadGeoCN: %v", err)
	}
	if err := mgr.LoadGeoCN("/nonexistent/geocn.mmdb"); err == nil {
		t.Fatal("expected error for missing geocn")
	}
	entry := mmdbMap(
		mmdbString("isp"), mmdbString("China Unicom"),
		mmdbString("net"), mmdbString("宽带"),
		mmdbString("province"), mmdbString("Beijing"),
		mmdbString("city"), mmdbString("Beijing"),
	)
	p := filepath.Join(t.TempDir(), "GeoCN.mmdb")
	if err := os.WriteFile(p, buildMinimalMMDB(entry), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := mgr.LoadGeoCN(p); err != nil {
		t.Fatalf("LoadGeoCN: %v", err)
	}
	// Reload again to exercise closing previous reader
	if err := mgr.LoadGeoCN(p); err != nil {
		t.Fatalf("LoadGeoCN reload: %v", err)
	}
	geo := mgr.Lookup(netip.MustParseAddr("114.114.114.114"))
	if geo.Province != "Beijing" || geo.ISP != "China Unicom" || geo.NetType != "宽带" {
		t.Fatalf("unexpected Manager.Lookup with GeoCN: %+v", geo)
	}
	mgr.Close()
}

func TestManagerLoadGeoCNNotFound(t *testing.T) {
	m := NewManager("")
	if err := m.LoadGeoCN(filepath.Join(t.TempDir(), "missing.mmdb")); err == nil {
		t.Fatal("expected error for missing geocn mmdb")
	}
	m.Close()
}
