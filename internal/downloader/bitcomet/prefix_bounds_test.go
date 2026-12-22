package bitcomet

import (
	"net/netip"
	"testing"
)

func TestPrefixBoundsCIDR(t *testing.T) {
	s, e := prefixBounds(netip.MustParsePrefix("192.0.2.5/32"))
	if s != "192.0.2.5" || e != "192.0.2.5" {
		t.Fatalf("single v4: %s - %s", s, e)
	}
	s, e = prefixBounds(netip.MustParsePrefix("192.0.2.5/24"))
	if s != "192.0.2.0" || e != "192.0.2.255" {
		t.Fatalf("/24 v4: %s - %s", s, e)
	}
	s, e = prefixBounds(netip.MustParsePrefix("0.0.0.0/0"))
	if s != "0.0.0.0" || e != "255.255.255.255" {
		t.Fatalf("/0 v4: %s - %s", s, e)
	}
	s, e = prefixBounds(netip.MustParsePrefix("2001:db8::1/120"))
	if s != "2001:db8::" || e != "2001:db8::ff" {
		t.Fatalf("/120 v6: %s - %s", s, e)
	}
}
