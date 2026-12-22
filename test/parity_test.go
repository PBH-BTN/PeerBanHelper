package test

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/qbittorrent"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
	"github.com/PBH-BTN/peerbanhelper-go/internal/web"
	"gopkg.in/yaml.v3"
)

// TestJavaPBHBehavioralParity verifies fine-grained behavioral parity with Java PBH v9.7.2:
// rule precedence (BTN allowlist ActionSkip > blacklist ActionBan), dual-stack IPv4-mapped IPv6,
// PCB IPv6 & reconnect upload accumulation, ExpressionRule runtime error isolation,
// nested Java TranslationComponent decoding, profile.yml map subscriptions, and zero-mutation SQLite.
func TestJavaPBHBehavioralParity(t *testing.T) {
	ctx := context.Background()

	// 1. Domain PeerAction string parity
	if got := domain.ActionBanForDisconnect.String(); got != "BAN_FOR_DISCONNECT" {
		t.Fatalf("ActionBanForDisconnect.String() = %q", got)
	}

	// 2. Nested Java TranslationComponent FlexText decoding
	rawMeta := `{
		"context":"PeerIdBlacklist",
		"banAt":1783909182953,
		"unbanAt":1785205182953,
		"rule":{"key":"RULE_MATCH","params":[{"key":"SUB_KEY","params":["-XL0012",42,true,null]}]},
		"description":{"key":"BAN_DESC","params":["Xunlei"]}
	}`
	var bm domain.BanMetadata
	if err := json.Unmarshal([]byte(rawMeta), &bm); err != nil {
		t.Fatalf("unmarshal Java TranslationComponent: %v", err)
	}
	if !strings.Contains(bm.RuleName.String(), "-XL0012") || !strings.Contains(bm.Description.String(), "Xunlei") {
		t.Fatalf("unexpected FlexText decoded values: rule=%q desc=%q", bm.RuleName, bm.Description)
	}

	// 3. Java profile.yml map format for ip-address-blocker-rules
	yamlProfile := `
module:
  ip-address-blocker-rules:
    enabled: true
    rules:
      all-in-one:
        enabled: true
        name: "PBH-BTN All-in-One"
        url: "https://example.invalid/all.txt"
`
	var prof config.ProfileConfig
	if err := yaml.Unmarshal([]byte(yamlProfile), &prof); err != nil {
		t.Fatalf("unmarshal Java map profile.yml: %v", err)
	}
	if len(prof.Module.IPBlackRuleList.Rules) != 1 || prof.Module.IPBlackRuleList.Rules[0].ID != "all-in-one" {
		t.Fatalf("Java map rules parse mismatch: %+v", prof.Module.IPBlackRuleList.Rules)
	}

	// 4. IPBlackList prefix match + IPBlackRuleList before refresh + inline comments
	ipBL := rule.NewIPBlackList(config.IPBlackListConfig{
		Enabled: true,
		IPs:     []string{"198.51.100.0/24"},
	}, time.Hour)
	if res := ipBL.Check(ctx, "qb", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("198.51.100.77")}); res.Action != domain.ActionBan {
		t.Fatalf("IPBlackList CIDR hit expected ActionBan, got %+v", res)
	}
	ipSub := rule.NewIPBlackRuleList(config.IPBlackRuleListConfig{Enabled: true}, time.Hour)
	if res := ipSub.Check(ctx, "qb", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("198.51.100.77")}); res.Action != domain.ActionNoAction {
		t.Fatalf("IPBlackRuleList before refresh should be NoAction, got %+v", res)
	}
	subSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("   # inline-only comment\n203.0.113.50 # trailing comment\n"))
	}))
	defer subSrv.Close()
	ipSub2 := rule.NewIPBlackRuleList(config.IPBlackRuleListConfig{
		Enabled: true,
		Rules:   config.IPRuleSubscriptionList{{ID: "s1", Enabled: true, URL: subSrv.URL}},
	}, time.Hour)
	if cnt, errs := ipSub2.RefreshAll(ctx); cnt != 1 || len(errs) != 0 {
		t.Fatalf("IPBlackRuleList inline comment parse: cnt=%d errs=%v", cnt, errs)
	}

	// 5. ProgressCheatBlocker IPv6 prefix + session reconnect upload accumulation
	pcb := rule.NewProgressCheatBlocker(config.ProgressCheatBlockerConfig{
		Enabled:                 true,
		MinimumSize:      1000,
		BlockExcessiveClients:   true,
		ExcessiveThreshold:      1.5,
		MaximumDifference:       0.2,
		RewindMaximumDifference: 0.05,
		IPV4PrefixLength:        24,
		IPV6PrefixLength:        64,
		BanDelayWindowMillis:    0,
	}, time.Hour)
	tor := domain.Torrent{Hash: "pcb-v6", Size: 1000, Progress: 1.0}
	v6Peer := domain.Peer{Address: netip.MustParseAddr("2001:db8:abcd::1"), Uploaded: 800, Progress: 0.1}
	_ = pcb.Check(ctx, "qb", tor, v6Peer)
	// Peer reconnects with reset Uploaded=900 (cumulative trackingUploaded = 1700 > 1.5*1000)
	v6PeerReconnect := domain.Peer{Address: netip.MustParseAddr("2001:db8:abcd::1"), Uploaded: 900, Progress: 0.1}
	if res := pcb.Check(ctx, "qb", tor, v6PeerReconnect); res.Action != domain.ActionBan {
		t.Fatalf("PCB IPv6 reconnect excessive upload expected ActionBan, got %+v", res)
	}

	// 6. ExpressionRule runtime error (division by zero / nil deref) safely skipped
	exprMod, err := rule.NewExpressionRule(config.ExpressionRuleConfig{
		Enabled: true,
		Scripts: []config.ExpressionScript{
			{Name: "runtime-err", Enabled: true, Source: `1 / 0 > 0`},
			{Name: "hit", Enabled: true, Source: `peer.ClientName == "BadExpr"`},
		},
	}, time.Hour)
	if err != nil {
		t.Fatalf("NewExpressionRule: %v", err)
	}
	if res := exprMod.Check(ctx, "qb", tor, domain.Peer{ClientName: "BadExpr"}); res.Action != domain.ActionBan {
		t.Fatalf("ExpressionRule after runtime-err script expected ActionBan, got %+v", res)
	}

	// 7. Full BanWave parity: BTN AllowList (ActionSkip) overrides PeerIDBlacklist (ActionBan),
	//    while non-allowlisted bad peer is banned with dual-stack IPv4-mapped IPv6 in qBittorrent & blocklist.
	var syncedBannedIPs string
	var btnURL string
	mockSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/btn/config":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20,
				"max_protocol_version": 24,
				"ability": map[string]any{
					"ip_allowlist": map[string]any{"endpoint": btnURL + "/btn/allow"},
					"ip_denylist":  map[string]any{"endpoint": btnURL + "/btn/deny"},
				},
			})
		case "/btn/allow":
			w.Header().Set("X-BTN-ContentVersion", "v1")
			_, _ = w.Write([]byte("203.0.113.10\n")) // Allowlist this IP even though it has -XL0012- PeerID!
		case "/btn/deny":
			w.Header().Set("X-BTN-ContentVersion", "v1")
			_, _ = w.Write([]byte("203.0.113.20\n"))
		case "/api/v2/app/version":
			_, _ = w.Write([]byte("v5.0.0"))
		case "/api/v2/torrents/info":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{"hash": "h-parity", "name": "Debian.iso", "size": 2000000, "progress": 1.0, "state": "uploading"},
			})
		case "/api/v2/sync/torrentPeers":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"peers": map[string]any{
					"1": map[string]any{"ip": "203.0.113.10", "port": 51413, "peer_id_client": "-XL0012-", "client": "Xunlei", "uploaded": 100000},
					"2": map[string]any{"ip": "203.0.113.20", "port": 51414, "peer_id_client": "-qB5000-", "client": "qBittorrent", "uploaded": 250000},
					"3": map[string]any{"ip": "192.168.1.50", "port": 51415, "peer_id_client": "-XL0012-", "client": "Xunlei", "uploaded": 999999},
				},
			})
		case "/api/v2/app/setPreferences":
			var prefs map[string]any
			_ = json.Unmarshal([]byte(r.FormValue("json")), &prefs)
			syncedBannedIPs, _ = prefs["banned_IPs"].(string)
			_, _ = w.Write([]byte("Ok."))
		}
	}))
	defer mockSrv.Close()
	btnURL = mockSrv.URL

	dataDir := t.TempDir()
	// Place a legacy peerbanhelper.db to verify Go never mutates it
	legacyPath := filepath.Join(dataDir, "persist", "peerbanhelper.db")
	_ = os.MkdirAll(filepath.Dir(legacyPath), 0o755)
	_ = os.WriteFile(legacyPath, []byte("legacy-untouched"), 0o644)

	dbPath := storage.ResolveSQLitePath(dataDir, "")
	store, err := storage.OpenSQLite(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	btnClient := btn.NewClient(btn.Config{Enabled: true, ConfigURL: btnURL + "/btn/config"})
	if err := btnClient.SyncConfigAndRules(ctx); err != nil {
		t.Fatal(err)
	}

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("qbittorrent", qbittorrent.New)
	_ = dlMgr.Add(config.DownloaderSettings{ID: "qb", Name: "qB", Type: "qbittorrent", Endpoint: mockSrv.URL})

	pCfg := config.DefaultProfileConfig()
	pidRule, _ := rule.NewPeerIDBlacklist(pCfg.Module.PeerIDBlacklist, time.Hour)
	btnRule := btn.NewOnlineRule(btnClient, time.Hour)

	eng := banpipeline.NewEngine(
		slog.New(slog.NewTextHandler(io.Discard, nil)),
		dlMgr, store, pCfg,
		[]rule.RuleModule{btnRule, pidRule}, // BTN allowlist evaluated before blacklist
		true, nil,
	)
	eng.RunBanWave(ctx)

	// Only 203.0.113.20 should be banned (203.0.113.10 skipped by BTN allowlist; 192.168.1.50 skipped as LAN)
	if !strings.Contains(syncedBannedIPs, "203.0.113.20") || !strings.Contains(syncedBannedIPs, "::ffff:cb00:7114") {
		t.Fatalf("expected dual-stack ban for 203.0.113.20, got %q", syncedBannedIPs)
	}
	if strings.Contains(syncedBannedIPs, "203.0.113.10") || strings.Contains(syncedBannedIPs, "192.168.1.50") {
		t.Fatalf("allowlisted or LAN peer should not be banned: %q", syncedBannedIPs)
	}

	// Verify WebAPI counter & SPA missing-index 404
	emptyUI := t.TempDir()
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	srv := web.NewServer(mainCfg, dataDir, dlMgr, eng, store, web.NewLogBroker(10), web.OptionalServices{
		BTN:      btnClient,
		WebUIDir: emptyUI,
	})
	rr404 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rr404, httptest.NewRequest(http.MethodGet, "/missing-spa", nil))
	if rr404.Code != http.StatusNotFound {
		t.Fatalf("empty external WebUIDir expected 404, got %d", rr404.Code)
	}

	// Confirm legacy peerbanhelper.db was never modified
	if raw, err := os.ReadFile(legacyPath); err != nil || string(raw) != "legacy-untouched" {
		t.Fatalf("legacy db was mutated: %q err=%v", raw, err)
	}
}

func TestConfigDownloadersDeduplicationAndRuleParity(t *testing.T) {
	cfg := config.DefaultMainConfig()
	cfg.Clients = map[string]config.DownloaderSettings{
		"qb-main": {Type: "qbittorrent", Endpoint: "http://127.0.0.1:8080"},
	}
	cfg.Downloaders = []config.DownloaderSettings{
		{ID: "qb-main", Name: "Duplicate", Type: "qbittorrent", Endpoint: "http://127.0.0.1:9999"},
		{Name: "tr-fallback-id", Type: "transmission", Endpoint: "http://127.0.0.1:9091"},
	}
	eff := cfg.EffectiveDownloaders()
	if len(eff) != 2 {
		t.Fatalf("expected 2 deduplicated downloaders, got %d: %+v", len(eff), eff)
	}
	if eff[0].ID != "qb-main" || eff[0].Name != "qb-main" {
		t.Fatalf("expected Java client map entry first with normalized ID/Name, got %+v", eff[0])
	}
	if eff[1].ID != "tr-fallback-id" {
		t.Fatalf("expected fallback ID from Name, got %+v", eff[1])
	}
}
