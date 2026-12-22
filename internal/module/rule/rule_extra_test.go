package rule

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBehavioralAndRuleEdgeCases(t *testing.T) {
	ctx := context.Background()
	tor := domain.Torrent{Hash: "h1", Size: 1000, Progress: 0.5}

	// 1. MultiDialingBlocker: disabled, invalid addr, IPv4 & IPv6 default prefix/threshold/window
	mdOff := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{Enabled: false}, time.Hour)
	if res := mdOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("disabled MultiDialingBlocker should not ban")
	}
	mdDef := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{Enabled: true}, time.Hour)
	if res := mdDef.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("first IPv4 peer should not ban")
	}
	if res := mdDef.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8::1")}); res.Action != domain.ActionNoAction {
		t.Fatal("first IPv6 peer should not ban")
	}

	// 2. AutoRangeBan: disabled, nil callback, IPv4 & IPv6 default prefix/threshold
	arbOff := NewAutoRangeBan(config.AutoRangeBanConfig{Enabled: false}, time.Hour, nil)
	if res := arbOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("disabled AutoRangeBan should not ban")
	}
	arbDef := NewAutoRangeBan(config.AutoRangeBanConfig{Enabled: true}, time.Hour, func() []netip.Prefix {
		return []netip.Prefix{netip.MustParsePrefix("2001:db8::2/128")}
	})
	if res := arbDef.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("IPv4 below default threshold should not ban")
	}
	if res := arbDef.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("2001:db8::1")}); res.Action != domain.ActionBan {
		t.Fatal("IPv6 with 1 banned peer in /64 should ban under Java default threshold=1")
	}

	// 3. IdleConnectionDosProtection: disabled, completed seeder, default minSpeed/maxIdle, second check before maxIdle
	idleOff := NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{Enabled: false}, time.Hour)
	if res := idleOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("disabled IdleDoS should not ban")
	}
	idleDef := NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{Enabled: true}, time.Hour)
	// Completed seeder on completed torrent
	if res := idleDef.Check(ctx, "dl", domain.Torrent{Hash: "h1", Progress: 1.0}, domain.Peer{Address: netip.MustParseAddr("1.2.3.4"), Progress: 1.0}); res.Action != domain.ActionNoAction {
		t.Fatal("completed seeder should not ban")
	}
	// First idle observation + second observation before 10m default expires
	pIdle := domain.Peer{Address: netip.MustParseAddr("1.2.3.5"), Progress: 0.2}
	_ = idleDef.Check(ctx, "dl", tor, pIdle)
	if res := idleDef.Check(ctx, "dl", tor, pIdle); res.Action != domain.ActionNoAction {
		t.Fatal("idle peer before maxIdle should not ban")
	}

	// 4. AntiVampire disabled
	avOff := NewAntiVampire(config.AntiVampireConfig{Enabled: false}, time.Hour)
	if res := avOff.Check(ctx, "dl", tor, domain.Peer{PeerID: "-XL0012-"}); res.Action != domain.ActionNoAction {
		t.Fatal("disabled AntiVampire should not ban")
	}

	// 5. ParseMatchRules edge cases & disabled rules
	rules, err := ParseMatchRules([]string{
		`{"method":"EQUALS","content":"exact"}`,
		`{"method":"ENDS_WITH","content":"xyz"}`,
		`{"method":"CONTAINS","content":"mid"}`,
		`{"method":"UNKNOWN","content":"abc"}`,
		"",
	})
	if err != nil || len(rules) != 4 {
		t.Fatalf("ParseMatchRules: len=%d err=%v", len(rules), err)
	}
	if !rules[0].matches("EXACT") || rules[0].matches("exact2") {
		t.Fatal("EQUALS mismatch")
	}
	if !rules[1].matches("abcxyz") || rules[1].matches("xyzabc") {
		t.Fatal("ENDS_WITH mismatch")
	}
	if !rules[2].matches("a-mid-b") || rules[3].matches("abc") {
		t.Fatal("CONTAINS / UNKNOWN mismatch")
	}

	// Disabled PeerID, ClientName, IPBlackList, PCB, ExpressionRule
	pidOff, _ := NewPeerIDBlacklist(config.PeerIDBlacklistConfig{Enabled: false}, time.Hour)
	if pidOff.Check(ctx, "dl", tor, domain.Peer{PeerID: "-XL0012-"}).Action != domain.ActionNoAction {
		t.Fatal("disabled PeerIDBlacklist should not ban")
	}
	cnOff, _ := NewClientNameBlacklist(config.ClientNameBlacklistConfig{Enabled: false}, time.Hour)
	if cnOff.Check(ctx, "dl", tor, domain.Peer{ClientName: "Xunlei"}).Action != domain.ActionNoAction {
		t.Fatal("disabled ClientNameBlacklist should not ban")
	}
	ipOff := NewIPBlackList(config.IPBlackListConfig{Enabled: false}, time.Hour)
	if ipOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}).Action != domain.ActionNoAction {
		t.Fatal("disabled IPBlackList should not ban")
	}
	pcbOff := NewProgressCheatBlocker(config.ProgressCheatBlockerConfig{Enabled: false}, time.Hour)
	if pcbOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}).Action != domain.ActionNoAction {
		t.Fatal("disabled PCB should not ban")
	}
	exprOff, _ := NewExpressionRule(config.ExpressionRuleConfig{Enabled: false}, time.Hour)
	if exprOff.Check(ctx, "dl", tor, domain.Peer{}).Action != domain.ActionNoAction {
		t.Fatal("disabled ExpressionRule should not ban")
	}

	// 6. IPBlackRuleList RefreshAll error paths (disabled sub, bad URL, HTTP 500, comments/blank lines)
	subSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/fail" {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		_, _ = w.Write([]byte("# comment\n\nnot-an-ip\n203.0.113.10\n"))
	}))
	defer subSrv.Close()

	ipSub := NewIPBlackRuleList(config.IPBlackRuleListConfig{
		Enabled: true,
		Rules: config.IPRuleSubscriptionList{
			{ID: "off", Enabled: false, URL: subSrv.URL + "/ok"},
			{ID: "badurl", Enabled: true, URL: "://bad-url"},
			{ID: "http500", Enabled: true, URL: subSrv.URL + "/fail"},
			{ID: "ok", Enabled: true, URL: subSrv.URL + "/ok"},
		},
	}, time.Hour)
	count, errs := ipSub.RefreshAll(ctx)
	if count != 1 || len(errs) != 2 {
		t.Fatalf("unexpected RefreshAll result: count=%d errs=%v", count, errs)
	}
}

func TestMultiDialEvictionAndIPSubDisabled(t *testing.T) {
	ctx := context.Background()
	md := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled: true, CacheLifespanSec: 1, TolerateNumIPs: 5,
	}, time.Hour)
	tor := domain.Torrent{Hash: "h-evict"}
	_ = md.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.1")})
	// Backdate the entry so the next Check triggers the eviction loop
	md.mu.Lock()
	for _, seen := range md.buckets {
		for ip := range seen {
			seen[ip] = time.Now().Add(-5 * time.Second)
		}
	}
	md.mu.Unlock()
	_ = md.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.2")})

	// IPBlackRuleList disabled Check + unreachable URL
	ipSubOff := NewIPBlackRuleList(config.IPBlackRuleListConfig{
		Enabled: false,
		Rules:   config.IPRuleSubscriptionList{{ID: "u", Enabled: true, URL: "http://127.0.0.1:1/x"}},
	}, time.Hour)
	if res := ipSubOff.Check(ctx, "dl", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("expected NoAction when disabled")
	}
	_, errs := ipSubOff.RefreshAll(ctx)
	if len(errs) == 0 {
		t.Fatal("expected connection refused error")
	}
}
