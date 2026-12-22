package ipdb

import (
	"net/netip"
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
