package rule

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
)

func TestPeerNameBlackRuleListFull(t *testing.T) {
	ctx := context.Background()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/bad" {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		_, _ = w.Write([]byte("# comment\n\nXunlei\n{\"method\":\"STARTS_WITH\",\"content\":\"BadBot\"}\n"))
	}))
	defer srv.Close()

	mod := NewPeerNameBlackRuleList(config.PeerNameBlackRuleListConfig{
		Enabled:     true,
		BanDuration: "60000",
	}, time.Hour)
	if mod.Name() == "" || mod.ConfigName() != "peer-name-black-rule-list" || !mod.Enabled() || !mod.ThreadSafe() {
		t.Fatalf("unexpected module metadata")
	}

	mod.SetRules(config.IPRuleSubscriptionList{
		{ID: "r1", Enabled: true, URL: srv.URL + "/ok"},
		{ID: "r2", Enabled: true, URL: srv.URL + "/bad"},
		{ID: "r3", Enabled: false, URL: srv.URL + "/ok"},
	})
	count, errs := mod.RefreshAll(ctx)
	if count != 2 || len(errs) != 1 {
		t.Fatalf("RefreshAll: count=%d errs=%v", count, errs)
	}

	res := mod.Check(ctx, "dl1", domain.Torrent{}, domain.Peer{ClientName: "Xunlei 9.0"})
	if res.Action != domain.ActionBan {
		t.Fatalf("expected ActionBan for Xunlei, got %+v", res)
	}
	res2 := mod.Check(ctx, "dl1", domain.Torrent{}, domain.Peer{ClientName: "BadBot/1.0"})
	if res2.Action != domain.ActionBan {
		t.Fatalf("expected ActionBan for BadBot, got %+v", res2)
	}
	res3 := mod.Check(ctx, "dl1", domain.Torrent{}, domain.Peer{ClientName: "qBittorrent/4.6"})
	if res3.Action != domain.ActionSkip {
		t.Fatalf("expected ActionSkip for qBittorrent, got %+v", res3)
	}
	res4 := mod.Check(ctx, "dl1", domain.Torrent{}, domain.Peer{ClientName: ""})
	if res4.Action != domain.ActionSkip {
		t.Fatalf("expected ActionSkip for empty client")
	}
}

func TestIPBlackRuleListSetRulesAndMultiDialV4V6(t *testing.T) {
	ctx := context.Background()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("203.0.113.0/24\n"))
	}))
	defer srv.Close()

	sub := NewIPBlackRuleList(config.IPBlackRuleListConfig{Enabled: true}, time.Hour)
	sub.SetRules(config.IPRuleSubscriptionList{{ID: "s1", Enabled: true, URL: srv.URL}})
	if n, _ := sub.RefreshAll(ctx); n != 1 {
		t.Fatalf("expected 1 rule after SetRules, got %d", n)
	}

	mdb := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled:            true,
		SubnetMaskLength:   24,
		SubnetMaskV6Length: 56,
		TolerateNumIPv4:    1,
		TolerateNumIPv6:    1,
	}, time.Hour)
	tor := domain.Torrent{Hash: "h1"}
	_ = mdb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.1")})
	if r := mdb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.2")}); r.Action != domain.ActionBan {
		t.Fatalf("expected IPv4 multi-dial ban with TolerateNumIPv4=1, got %+v", r)
	}
	_ = mdb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8:1::1")})
	if r := mdb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8:1::2")}); r.Action != domain.ActionBan {
		t.Fatalf("expected IPv6 multi-dial ban with TolerateNumIPv6=1, got %+v", r)
	}
}

func TestIPBlackListGeoIPASNRegionCityNetType(t *testing.T) {
	tmpDir := t.TempDir()
	mStr := func(s string) []byte {
		if len(s) < 29 {
			return append([]byte{byte(2<<5 | len(s))}, []byte(s)...)
		}
		return append([]byte{byte(2<<5 | 29), byte(len(s) - 29)}, []byte(s)...)
	}
	mU32 := func(v uint32) []byte { return []byte{6<<5 | 4, byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)} }
	mU16 := func(v uint16) []byte { return []byte{5<<5 | 2, byte(v >> 8), byte(v)} }
	mMap := func(pairs ...[]byte) []byte {
		out := []byte{byte(7<<5 | (len(pairs) / 2))}
		for _, p := range pairs {
			out = append(out, p...)
		}
		return out
	}
	buildMMDB := func(entry []byte) []byte {
		tree := make([]byte, 8)
		tree[3], tree[7] = 17, 17
		var buf bytes.Buffer
		buf.Write(tree)
		buf.Write(make([]byte, 16))
		buf.Write(entry)
		buf.Write([]byte("\xab\xcd\xefMaxMind.com"))
		buf.Write(mMap(
			mStr("node_count"), mU32(1),
			mStr("record_size"), mU16(32),
			mStr("ip_version"), mU16(4),
			mStr("database_type"), mStr("Test"),
			mStr("binary_format_major_version"), mU16(2),
			mStr("binary_format_minor_version"), mU16(0),
		))
		return buf.Bytes()
	}

	cityPath := filepath.Join(tmpDir, "city.mmdb")
	asnPath := filepath.Join(tmpDir, "asn.mmdb")
	cnPath := filepath.Join(tmpDir, "geocn.mmdb")
	_ = os.WriteFile(cityPath, buildMMDB(mMap(
		mStr("country"), mMap(mStr("iso_code"), mStr("CN"), mStr("names"), mMap(mStr("en"), mStr("China"))),
		mStr("city"), mMap(mStr("names"), mMap(mStr("en"), mStr("Shenzhen"))),
	)), 0o644)
	_ = os.WriteFile(asnPath, buildMMDB(mMap(
		mStr("autonomous_system_number"), mU32(4134),
		mStr("autonomous_system_organization"), mStr("Chinanet"),
	)), 0o644)
	_ = os.WriteFile(cnPath, buildMMDB(mMap(
		mStr("isp"), mStr("China Telecom"),
		mStr("net"), mStr("datacenter"),
		mStr("province"), mStr("Guangdong"),
		mStr("city"), mStr("Shenzhen"),
	)), 0o644)

	mgr := ipdb.NewManager(tmpDir)
	_ = mgr.Load(cityPath, asnPath)
	_ = mgr.LoadGeoCN(cnPath)
	defer mgr.Close()

	peer := domain.Peer{Address: netip.MustParseAddr("114.114.114.114"), Port: 6881}
	ctx := context.Background()

	// ASN hit
	rASN := NewIPBlackList(config.IPBlackListConfig{Enabled: true, ASNs: []string{"4134"}}, time.Hour)
	rASN.SetIPDB(mgr)
	if res := rASN.Check(ctx, "dl1", domain.Torrent{}, peer); res.Action != domain.ActionBan {
		t.Fatalf("expected ASN ban, got %+v", res)
	}
	// Region hit
	rReg := NewIPBlackList(config.IPBlackListConfig{Enabled: true, Regions: []string{"CN"}}, time.Hour)
	rReg.SetIPDB(mgr)
	if res := rReg.Check(ctx, "dl1", domain.Torrent{}, peer); res.Action != domain.ActionBan {
		t.Fatalf("expected Region ban, got %+v", res)
	}
	// City hit
	rCity := NewIPBlackList(config.IPBlackListConfig{Enabled: true, Cities: []string{"shenzhen"}}, time.Hour)
	rCity.SetIPDB(mgr)
	if res := rCity.Check(ctx, "dl1", domain.Torrent{}, peer); res.Action != domain.ActionBan {
		t.Fatalf("expected City ban, got %+v", res)
	}
	// NetType hit
	rNet := NewIPBlackList(config.IPBlackListConfig{Enabled: true, NetType: map[string]bool{"datacenter": true}}, time.Hour)
	rNet.SetIPDB(mgr)
	if res := rNet.Check(ctx, "dl1", domain.Torrent{}, peer); res.Action != domain.ActionBan {
		t.Fatalf("expected NetType ban, got %+v", res)
	}
}

func TestPeerNameSubErrorPathsAndMultiDialingEdgeCases(t *testing.T) {
	sub := NewPeerNameBlackRuleList(config.PeerNameBlackRuleListConfig{
		Enabled: true,
		Rules: config.IPRuleSubscriptionList{
			{ID: "badurl", Enabled: true, URL: "://invalid"},
			{ID: "unreachable", Enabled: true, URL: "http://127.0.0.1:1/nope"},
			{ID: "disabled", Enabled: false, URL: "http://127.0.0.1:1/off"},
		},
	}, time.Hour)
	if n, errs := sub.RefreshAll(context.Background()); n != 0 || len(errs) != 2 {
		t.Fatalf("expected 0 entries and 2 errors, got n=%d errs=%v", n, errs)
	}
	cfg := config.DefaultProfileConfig().Module.MultiDialingBlocker
	cfg.Enabled = true
	cfg.TolerateNumIPv6 = 1
	cfg.SubnetMaskV6Length = 56
	mdb := NewMultiDialingBlocker(cfg, time.Hour)
	tr := domain.Torrent{ID: "t1", Hash: "h1"}
	ctx := context.Background()
	if r := mdb.Check(ctx, "dl1", tr, domain.Peer{}); r.Action != domain.ActionNoAction {
		t.Fatalf("expected ActionNoAction for invalid IP, got %+v", r)
	}
	_ = mdb.Check(ctx, "dl1", tr, domain.Peer{Address: netip.MustParseAddr("2001:db8:1::1"), Port: 1})
	if r := mdb.Check(ctx, "dl1", tr, domain.Peer{Address: netip.MustParseAddr("2001:db8:1::2"), Port: 2}); r.Action != domain.ActionBan {
		t.Fatalf("expected ActionBan for IPv6 multi-dialing, got %+v", r)
	}
}
