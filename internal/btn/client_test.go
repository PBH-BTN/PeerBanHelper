package btn

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBTNClientV24AndOnlineRule(t *testing.T) {
	ctx := context.Background()
	var submitted int
	var heartbeats int
	var srvURL string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/config":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20,
				"max_protocol_version": 24,
				"ability": map[string]any{
					"ip_allowlist":       map[string]any{"endpoint": srvURL + "/allow"},
					"ip_denylist":        map[string]any{"endpoint": srvURL + "/deny"},
					"ip_permissivelist":  map[string]any{"endpoint": srvURL + "/perm"},
					"rule_peer_identity": map[string]any{"endpoint": srvURL + "/peer-id"},
					"heartbeat":          map[string]any{"endpoint": srvURL + "/heartbeat"},
					"submit_bans":        map[string]any{"endpoint": srvURL + "/submit"},
				},
			})
		case "/config-legacy":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ability": map[string]any{
					"rules": map[string]any{"endpoint": srvURL + "/rules-legacy"},
				},
			})
		case "/allow":
			if r.URL.Query().Get("rev") == "v-allow-1" {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("X-BTN-ContentVersion", "v-allow-1")
			_, _ = w.Write([]byte("# comment\n\n166.88.142.181\nnot-an-ip\n"))
		case "/deny":
			if r.URL.Query().Get("rev") == "v-deny-1" {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("X-BTN-ContentVersion", "v-deny-1")
			_, _ = w.Write([]byte("# manual\n58.253.117.0/24\n"))
		case "/perm":
			if r.URL.Query().Get("rev") == "v-perm-1" {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("X-BTN-ContentVersion", "v-perm-1")
			_, _ = w.Write([]byte("112.46.3.0/24\n"))
		case "/peer-id":
			if r.URL.Query().Get("rev") == "rev-24" {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("X-BTN-ContentVersion", "rev-24")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"version": "",
				"ip":      map[string][]string{"g1": {"203.0.113.0/24", "198.51.100.9"}},
				"peer_id": map[string][]string{
					"p1": {`{"method":"STARTS_WITH","content":"-PC0200"}`, `{"method":"ENDS_WITH","content":"ZZ"}`, `{"method":"REGEX","content":"["}`, ""},
				},
				"client_name": map[string][]string{
					"c1": {`{"method":"CONTAINS","content":"devel"}`, `{"method":"EQUALS","content":"ExactBad"}`, `{"method":"REGEX","content":"^evil-[0-9]+$"}`},
				},
				"port": map[string][]int{"pt1": {65500}},
			})
		case "/rules-legacy":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"version":     "v42",
				"peer_id":     []string{"-BAD"},
				"client_name": []string{"EvilClient"},
				"ip":          []string{"203.0.113.0/24"},
			})
		case "/heartbeat":
			heartbeats++
			_ = json.NewEncoder(w).Encode(map[string]any{"external_ip": "198.51.100.55"})
		case "/submit":
			submitted++
			w.WriteHeader(http.StatusOK)
		default:
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer srv.Close()
	srvURL = srv.URL

	// Disabled client no-op
	off := NewClient(Config{Enabled: false})
	if err := off.SyncConfigAndRules(ctx); err != nil {
		t.Fatal(err)
	}
	if err := off.SubmitBans(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if err := off.SendHeartbeat(ctx); err != nil {
		t.Fatal(err)
	}

	// Enabled v20-24 client full flow
	c := NewClient(Config{Enabled: true, ConfigURL: srvURL + "/config", AppID: "app1", AppSecret: "sec1", Submit: true})
	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("SyncConfigAndRules pass 1: %v", err)
	}
	st := c.Status()
	if !st.Connected || st.MinProtocolVersion != 20 || st.MaxProtocolVersion != 24 || st.ExternalIP != "198.51.100.55" {
		t.Fatalf("unexpected BTN v24 status: %+v", st)
	}
	if st.AllowListCount != 1 || st.DenyListCount != 1 || st.PermissiveListCount != 1 || st.RuleVersion != "rev-24" {
		t.Fatalf("unexpected rule counts: %+v", st)
	}

	// Second sync hits 304 Not Modified on all 4 endpoints and retains rules
	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("SyncConfigAndRules pass 2 (304): %v", err)
	}
	if heartbeats != 2 || c.Status().RuleCount != st.RuleCount {
		t.Fatalf("304 incremental sync mismatch: hb=%d count=%d", heartbeats, c.Status().RuleCount)
	}

	// OnlineRule priority & matching checks
	rule := NewOnlineRule(c, time.Hour)
	if rule.Name() != "BtnNetworkOnline" || !rule.Enabled() {
		t.Fatal("OnlineRule meta")
	}
	// Allowlist takes precedence -> ActionSkip
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("166.88.142.181"), PeerID: "-PC0200-"}); res.Action != domain.ActionSkip {
		t.Fatalf("BTN allowlist expected ActionSkip, got %+v", res)
	}
	// Denylist -> ActionBan
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("58.253.117.10")}); res.Action != domain.ActionBan {
		t.Fatalf("BTN denylist expected ActionBan, got %+v", res)
	}
	// Peer identity IP, PeerID (STARTS_WITH, ENDS_WITH), ClientName (CONTAINS, EQUALS, REGEX), Port
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("203.0.113.5")}); res.Action != domain.ActionBan {
		t.Fatalf("BTN IP rule hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), PeerID: "-PC0200-123"}); res.Action != domain.ActionBan {
		t.Fatalf("BTN PeerID STARTS_WITH hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), PeerID: "abcZZ"}); res.Action != domain.ActionBan {
		t.Fatalf("BTN PeerID ENDS_WITH hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), ClientName: "my-devel-build"}); res.Action != domain.ActionBan {
		t.Fatalf("BTN Client CONTAINS hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), ClientName: "exactbad"}); res.Action != domain.ActionBan {
		t.Fatalf("BTN Client EQUALS hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), ClientName: "Evil-99"}); res.Action != domain.ActionBan {
		t.Fatalf("BTN Client REGEX hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), Port: 65500}); res.Action != domain.ActionBan {
		t.Fatalf("BTN Port hit failed: %+v", res)
	}
	if res := rule.Check(ctx, "d1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("8.8.8.8"), ClientName: "Good"}); res.Action != domain.ActionNoAction {
		t.Fatalf("BTN miss failed: %+v", res)
	}

	// Legacy flat rules fallback
	cLeg := NewClient(Config{Enabled: true, ConfigURL: srvURL + "/config-legacy"})
	if err := cLeg.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("legacy SyncConfigAndRules: %v", err)
	}
	if cLeg.Status().RuleVersion != "v42" || cLeg.Status().PeerIdentityRuleCount != 3 {
		t.Fatalf("legacy rules mismatch: %+v", cLeg.Status())
	}

	// SubmitBans
	if err := c.SubmitBans(ctx, []domain.BanMetadata{{Context: "test"}}); err != nil || submitted != 1 {
		t.Fatalf("SubmitBans failed: submitted=%d err=%v", submitted, err)
	}
	if err := c.SubmitBans(ctx, nil); err != nil {
		t.Fatal("empty SubmitBans should succeed")
	}

	// Error handling
	bad := NewClient(Config{Enabled: true, ConfigURL: srvURL + "/fail"})
	if err := bad.SyncConfigAndRules(ctx); err == nil {
		t.Fatal("expected HTTP 500 error")
	}
	if bad.Status().LastError == "" {
		t.Fatal("expected LastError populated")
	}
}

// TestBTNLiveSparkle exercises the real Sparkle BTN server when BTN_APP_ID & BTN_APP_SECRET are set.
func TestBTNLiveSparkle(t *testing.T) {
	appID := os.Getenv("BTN_APP_ID")
	appSecret := os.Getenv("BTN_APP_SECRET")
	if appID == "" || appSecret == "" {
		t.Skip("BTN_APP_ID / BTN_APP_SECRET not set; skipping live Sparkle BTN test")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	c := NewClient(Config{
		Enabled:   true,
		Submit:    false,
		ConfigURL: "https://sparkle.ghostchu.com/ping/config",
		AppID:     appID,
		AppSecret: appSecret,
		UserAgent: os.Getenv("BTN_UA"),
	})

	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("live SyncConfigAndRules pass 1 failed: %v", err)
	}
	st1 := c.Status()
	t.Logf("Live BTN Pass 1: connected=%v proto=%d..%d externalIP=%s allow=%d deny=%d perm=%d peerID=%d total=%d version=%s",
		st1.Connected, st1.MinProtocolVersion, st1.MaxProtocolVersion, st1.ExternalIP,
		st1.AllowListCount, st1.DenyListCount, st1.PermissiveListCount, st1.PeerIdentityRuleCount, st1.RuleCount, st1.RuleVersion)
	if !st1.Connected || st1.RuleCount == 0 || st1.ExternalIP == "" {
		t.Fatalf("unexpected live BTN status: %+v", st1)
	}

	// Pass 2: verify 304 Not Modified incremental sync preserves all rules
	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("live SyncConfigAndRules pass 2 (304) failed: %v", err)
	}
	st2 := c.Status()
	if st2.RuleCount != st1.RuleCount {
		t.Fatalf("pass 2 rule count changed unexpectedly: %d != %d", st2.RuleCount, st1.RuleCount)
	}

	// Verify real rule matching
	or := NewOnlineRule(c, time.Hour)
	if res := or.Check(ctx, "qb", domain.Torrent{Hash: "h1"}, domain.Peer{
		Address: netip.MustParseAddr("198.51.100.1"), PeerID: "-PC0200-test",
	}); res.Action != domain.ActionBan {
		t.Fatalf("expected live -PC0200 PeerID ban, got %+v", res)
	}
	if res := or.Check(ctx, "qb", domain.Torrent{Hash: "h1"}, domain.Peer{
		Address: netip.MustParseAddr("198.51.100.2"), ClientName: "libtorrent/2.0.7.0",
	}); res.Action != domain.ActionBan {
		t.Fatalf("expected live libtorrent/2.0.7.0 ClientName ban, got %+v", res)
	}
	if res := or.Check(ctx, "qb", domain.Torrent{Hash: "h1"}, domain.Peer{
		Address: netip.MustParseAddr("198.51.100.99"), PeerID: "-qB5000-", ClientName: "qBittorrent/5.0.0",
	}); res.Action != domain.ActionNoAction {
		t.Fatalf("expected clean peer NoAction, got %+v", res)
	}
}
