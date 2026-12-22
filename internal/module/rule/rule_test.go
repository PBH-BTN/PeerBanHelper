package rule

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestMatchRulesAllMethodsAndNestedIf(t *testing.T) {
	raw := []string{
		`{"method":"STARTS_WITH","content":"-HP"}`,
		`{"method":"ENDS_WITH","content":"-bad"}`,
		`{"method":"CONTAINS","content":"vampire"}`,
		`{"method":"EQUALS","content":"exact"}`,
		`{"method":"REGEX","content":"^foo[0-9]+$"}`,
		`{"method":"LENGTH","min":2,"max":3}`,
		`{"method":"STARTS_WITH","content":"-OK","hit":"FALSE","miss":"DEFAULT"}`,
		`{"method":"CONTAINS","content":"must","hit":"DEFAULT","miss":"TRUE"}`,
		`{"method":"STARTS_WITH","content":"-IF","if":{"method":"ENDS_WITH","content":"99"}}`,
		`{"method":"STARTS_WITH","content":"-NOIF","if":{"method":"EQUALS","content":"never"}}`,
		`{"method":"UNKNOWN","content":"x"}`,
	}
	rules, err := ParseMatchRules(raw)
	if err != nil {
		t.Fatalf("ParseMatchRules: %v", err)
	}
	if rules[0].Evaluate("-hp001") != domain.ActionBan {
		t.Fatal("STARTS_WITH failed")
	}
	if rules[1].Evaluate("abc-BAD") != domain.ActionBan {
		t.Fatal("ENDS_WITH failed")
	}
	if rules[2].Evaluate("myVampireClient") != domain.ActionBan {
		t.Fatal("CONTAINS failed")
	}
	if rules[3].Evaluate("EXACT") != domain.ActionBan {
		t.Fatal("EQUALS failed")
	}
	if rules[4].Evaluate("foo123") != domain.ActionBan || rules[4].Evaluate("bar") != domain.ActionNoAction {
		t.Fatal("REGEX failed")
	}
	if rules[5].Evaluate("ab") != domain.ActionBan || rules[5].Evaluate("a") != domain.ActionNoAction || rules[5].Evaluate("abcd") != domain.ActionNoAction {
		t.Fatal("LENGTH failed")
	}
	if rules[6].Evaluate("-ok1") != domain.ActionSkip {
		t.Fatal("hit=FALSE -> SKIP failed")
	}
	if rules[7].Evaluate("missing") != domain.ActionBan || rules[7].Evaluate("must") != domain.ActionNoAction {
		t.Fatal("miss=TRUE -> BAN failed")
	}
	if rules[8].Evaluate("-if99") != domain.ActionBan || rules[8].Evaluate("-if00") != domain.ActionNoAction {
		t.Fatal("nested if failed")
	}
	if rules[9].Evaluate("-noif") != domain.ActionNoAction {
		t.Fatal("nested if false skip failed")
	}
	if rules[10].Evaluate("x") != domain.ActionNoAction {
		t.Fatal("unknown method should be NO_ACTION")
	}

	// Plain string fallback & error cases
	if _, err := ParseMatchRules([]string{"-XL"}); err == nil {
		t.Fatal("expected error on non-JSON rule")
	}
	if _, err := ParseMatchRules([]string{`{"method":"REGEX","content":"["}`}); err == nil {
		t.Fatal("expected invalid regex error")
	}
	if _, err := ParseMatchRules([]string{`{"method":"STARTS_WITH","content":"a","if":{"method":"REGEX","content":"["}}`}); err == nil {
		t.Fatal("expected invalid nested if regex error")
	}
	if _, err := ParseMatchRules([]string{`{invalid json`}); err == nil {
		t.Fatal("expected invalid JSON error")
	}
}

func TestStaticAndExpressionRules(t *testing.T) {
	ctx := context.Background()
	tor := domain.Torrent{Hash: "h1", Name: "iso", Size: 200 * 1024 * 1024, Progress: 1.0}
	peer := domain.Peer{
		Address:    netip.MustParseAddr("203.0.113.5"),
		Port:       6881,
		PeerID:     "-HP0001-",
		ClientName: "pcdn-filler/1.0",
		Uploaded:   1000,
	}

	pid, err := NewPeerIDBlacklist(config.PeerIDBlacklistConfig{Enabled: true, BanDuration: "60000", BannedPeerID: []string{`{"method":"STARTS_WITH","content":"-hp"}`}}, time.Hour)
	if err != nil || pid.Name() != "PeerIdBlacklist" || !pid.Enabled() {
		t.Fatalf("NewPeerIDBlacklist failed: %v", err)
	}
	if res := pid.Check(ctx, "d1", tor, peer); res.Action != domain.ActionBan {
		t.Fatalf("PeerID check failed: %+v", res)
	}
	if res := pid.Check(ctx, "d1", tor, domain.Peer{PeerID: "-qB5000-"}); res.Action != domain.ActionNoAction {
		t.Fatalf("PeerID miss failed: %+v", res)
	}
	if _, err := NewPeerIDBlacklist(config.PeerIDBlacklistConfig{Enabled: true, BannedPeerID: []string{`{"method":"REGEX","content":"["}`}}, time.Hour); err == nil {
		t.Fatal("expected PeerID invalid regex error")
	}

	cnb, err := NewClientNameBlacklist(config.ClientNameBlacklistConfig{Enabled: true, BanDuration: "default", BannedClientName: []string{`{"method":"STARTS_WITH","content":"pcdn-filler"}`}}, time.Hour)
	if err != nil || cnb.Name() != "ClientNameBlacklist" || !cnb.Enabled() {
		t.Fatalf("NewClientNameBlacklist failed: %v", err)
	}
	if res := cnb.Check(ctx, "d1", tor, peer); res.Action != domain.ActionBan {
		t.Fatalf("ClientName check failed: %+v", res)
	}
	if res := cnb.Check(ctx, "d1", tor, domain.Peer{ClientName: "qBittorrent"}); res.Action != domain.ActionNoAction {
		t.Fatalf("ClientName miss failed: %+v", res)
	}
	if _, err := NewClientNameBlacklist(config.ClientNameBlacklistConfig{Enabled: true, BannedClientName: []string{`{"method":"REGEX","content":"["}`}}, time.Hour); err == nil {
		t.Fatal("expected ClientName invalid regex error")
	}

	ipb := NewIPBlackList(config.IPBlackListConfig{Enabled: true, IPs: []string{"203.0.113.0/24", "198.51.100.7", "bad-ip"}, Ports: []uint16{6881}}, time.Hour)
	if ipb.Name() != "IPBlackList" || !ipb.Enabled() {
		t.Fatal("IPBlackList meta")
	}
	if res := ipb.Check(ctx, "d1", tor, peer); res.Action != domain.ActionBan {
		t.Fatalf("IPBlackList CIDR hit failed: %+v", res)
	}
	if res := ipb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("192.0.2.1"), Port: 6881}); res.Action != domain.ActionBan {
		t.Fatalf("IPBlackList port hit failed: %+v", res)
	}
	if res := ipb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("192.0.2.1"), Port: 51413}); res.Action != domain.ActionNoAction {
		t.Fatalf("IPBlackList miss failed: %+v", res)
	}

	expr, err := NewExpressionRule(config.ExpressionRuleConfig{
		Enabled: true,
		Scripts: []config.ExpressionScript{
			{Name: "disabled", Enabled: false, Source: "true"},
			{Name: "block-high-up", Enabled: true, Source: `peer.Uploaded > 500 && peer.ClientName contains "pcdn"`},
		},
	}, time.Hour)
	if err != nil || expr.Name() != "ExpressionRule" || !expr.Enabled() {
		t.Fatalf("NewExpressionRule: %v", err)
	}
	if res := expr.Check(ctx, "d1", tor, peer); res.Action != domain.ActionBan {
		t.Fatalf("ExpressionRule hit failed: %+v", res)
	}
	if res := expr.Check(ctx, "d1", tor, domain.Peer{}); res.Action != domain.ActionNoAction {
		t.Fatalf("ExpressionRule miss failed: %+v", res)
	}
	if _, err := NewExpressionRule(config.ExpressionRuleConfig{Enabled: true, Scripts: []config.ExpressionScript{{Name: "bad", Enabled: true, Source: "1 +"}}}, time.Hour); err == nil {
		t.Fatal("expected compile error")
	}
}

func TestIPBlackRuleListAndStreamParser(t *testing.T) {
	ctx := context.Background()
	body := "# comment\n203.0.113.0/24\n198.51.100.5\n192.0.2.10-192.0.2.20\nLabel:198.51.100.10-198.51.100.20\ninvalid-line\n"
	prefixes, ranges, err := ParseIPRuleStream(strings.NewReader(body))
	if err != nil || len(prefixes) != 2 || len(ranges) != 2 {
		t.Fatalf("ParseIPRuleStream = %d prefixes, %d ranges, err=%v", len(prefixes), len(ranges), err)
	}
	if !ranges[0].contains(netip.MustParseAddr("192.0.2.15")) || ranges[0].contains(netip.MustParseAddr("192.0.2.25")) || ranges[0].contains(netip.MustParseAddr("2001:db8::1")) {
		t.Fatal("ipRange.contains mismatch")
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/ok" {
			_, _ = w.Write([]byte(body))
			return
		}
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer srv.Close()

	sub := NewIPBlackRuleList(config.IPBlackRuleListConfig{
		Enabled: true,
		Rules: config.IPRuleSubscriptionList{
			{ID: "disabled", Name: "off", URL: srv.URL + "/ok", Enabled: false},
			{ID: "good", Name: "good", URL: srv.URL + "/ok", Enabled: true},
			{ID: "bad", Name: "bad", URL: srv.URL + "/fail", Enabled: true},
		},
	}, time.Hour)
	if sub.Name() != "IPBlackRuleList" || !sub.Enabled() {
		t.Fatal("IPBlackRuleList meta")
	}
	count, errs := sub.RefreshAll(ctx)
	if count != 4 || len(errs) != 1 {
		t.Fatalf("RefreshAll count=%d errs=%v", count, errs)
	}
	if res := sub.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("203.0.113.99")}); res.Action != domain.ActionBan {
		t.Fatalf("sub CIDR hit failed: %+v", res)
	}
	if res := sub.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("192.0.2.15")}); res.Action != domain.ActionBan {
		t.Fatalf("sub range hit failed: %+v", res)
	}
	if res := sub.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8")}); res.Action != domain.ActionNoAction {
		t.Fatalf("sub miss failed: %+v", res)
	}
}

func TestBehavioralModules(t *testing.T) {
	ctx := context.Background()
	tor := domain.Torrent{Hash: "t1", Size: 100 * 1024 * 1024, Progress: 1.0}

	// 1. ProgressCheatBlocker: excessive upload + rewind + progress difference
	pcb := NewProgressCheatBlocker(config.ProgressCheatBlockerConfig{
		Enabled:                 true,
		MinimumSize:             1024,
		MaximumDifference:       0.1,
		RewindMaximumDifference: 0.05,
		BlockExcessiveClients:   true,
		ExcessiveThreshold:      1.5,
		FastPCBTestPercentage:   0.1,
		BanDelayWindowMillis:    0,
	}, time.Hour)
	if pcb.Name() != "ProgressCheatBlocker" || !pcb.Enabled() {
		t.Fatal("PCB meta")
	}
	// Small torrent skipped
	if res := pcb.Check(ctx, "d1", domain.Torrent{Hash: "small", Size: 10}, domain.Peer{Address: netip.MustParseAddr("1.1.1.1")}); res.Action != domain.ActionNoAction {
		t.Fatal("small torrent should skip")
	}
	// Excessive client
	if res := pcb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("203.0.113.1"), Uploaded: 200 * 1024 * 1024, Progress: 0.5}); res.Action != domain.ActionBan {
		t.Fatalf("PCB excessive failed: %+v", res)
	}
	// Progress difference cheat
	pDiff := domain.Peer{Address: netip.MustParseAddr("203.0.113.2"), Uploaded: 50 * 1024 * 1024, Progress: 0.05}
	_ = pcb.Check(ctx, "d1", tor, pDiff)
	if res := pcb.Check(ctx, "d1", tor, pDiff); res.Action != domain.ActionBan {
		t.Fatalf("PCB diff failed: %+v", res)
	}
	// Rewind cheat
	pRew := domain.Peer{Address: netip.MustParseAddr("203.0.113.3"), Uploaded: 10 * 1024 * 1024, Progress: 0.8}
	_ = pcb.Check(ctx, "d1", tor, pRew)
	pRew.Progress = 0.2
	if res := pcb.Check(ctx, "d1", tor, pRew); res.Action != domain.ActionBan {
		t.Fatalf("PCB rewind failed: %+v", res)
	}

	// 2. MultiDialingBlocker
	mdb := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled:            true,
		SubnetMaskLength:   24,
		SubnetMaskV6Length: 64,
		TolerateNumIPs:     2,
		CacheLifespanSec:   60,
	}, time.Hour)
	if mdb.Name() != "MultiDialingBlocker" || !mdb.Enabled() {
		t.Fatal("MDB meta")
	}
	_ = mdb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("203.0.113.1")})
	_ = mdb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("203.0.113.2")})
	if res := mdb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("203.0.113.3")}); res.Action != domain.ActionBan {
		t.Fatalf("MDB IPv4 ban failed: %+v", res)
	}
	_ = mdb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8::1")})

	// 3. AutoRangeBan
	active := []netip.Prefix{
		netip.MustParsePrefix("198.51.100.1/32"),
		netip.MustParsePrefix("198.51.100.2/32"),
		netip.MustParsePrefix("2001:db8::1/128"),
	}
	arb := NewAutoRangeBan(config.AutoRangeBanConfig{Enabled: true, IPV4Prefix: 24, IPV6Prefix: 64, Threshold: 2}, time.Hour, func() []netip.Prefix { return active })
	if arb.Name() != "AutoRangeBan" || !arb.Enabled() {
		t.Fatal("ARB meta")
	}
	if res := arb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.99")}); res.Action != domain.ActionBan {
		t.Fatalf("ARB IPv4 failed: %+v", res)
	}
	if res := arb.Check(ctx, "d1", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8::2")}); res.Action != domain.ActionNoAction {
		t.Fatalf("ARB IPv6 below threshold failed: %+v", res)
	}

	// 4. IdleConnectionDosProtection
	idle := NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{
		Enabled:                   true,
		MaxAllowedIdleTimeMillis:  1000,
		MinStatusChangeSpeedBytes: 1024,
		ProtectMode:               2,
	}, time.Hour)
	if idle.Name() != "Idle Connection DoS Protection" || !idle.Enabled() {
		t.Fatal("Idle meta")
	}
	pIdle := domain.Peer{Address: netip.MustParseAddr("192.0.2.5"), Port: 6881, Progress: 0.1, UploadSpeed: 0, DownloadSpeed: 0}
	_ = idle.Check(ctx, "d1", tor, pIdle)
	// Fast-forward first-seen timestamp
	idle.mu.Lock()
	for _, v := range idle.idleConnections {
		v.idleStartTime = time.Now().Add(-5 * time.Second)
	}
	idle.mu.Unlock()
	if res := idle.Check(ctx, "d1", tor, pIdle); res.Action != domain.ActionBan {
		t.Fatalf("Idle DoS ban failed: %+v", res)
	}
	// Active peer resets idle timer
	pActive := domain.Peer{Address: netip.MustParseAddr("192.0.2.6"), Port: 6881, UploadSpeed: 5000}
	if res := idle.Check(ctx, "d1", tor, pActive); res.Action != domain.ActionNoAction {
		t.Fatalf("Active peer should not be banned")
	}

	// 5. AntiVampire
	av := NewAntiVampire(config.AntiVampireConfig{Enabled: true, Presets: config.AntiVampirePresetsConfig{Xunlei: config.AntiVampirePresetToggle{Enabled: true}}}, time.Hour)
	if av.Name() != "Anti Vampire" || !av.Enabled() {
		t.Fatal("AV meta")
	}
	if res := av.Check(ctx, "d1", domain.Torrent{Hash: "t1", Progress: 1.0}, domain.Peer{ClientName: "Xunlei 0.0.1.9", PeerID: "-XL0019-", Uploaded: 2 * 1024 * 1024, Downloaded: 0, Progress: 0.05}); res.Action != domain.ActionBan {
		t.Fatalf("AntiVampire ban failed: %+v", res)
	}
	if res := av.Check(ctx, "d1", tor, domain.Peer{ClientName: "qBittorrent/5.0", PeerID: "-qB5000-", Uploaded: 100, Downloaded: 100, Progress: 0.5}); res.Action != domain.ActionNoAction {
		t.Fatalf("AntiVampire normal peer failed: %+v", res)
	}
}
