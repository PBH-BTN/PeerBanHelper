package test

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/qbittorrent"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/transmission"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
	"github.com/PBH-BTN/peerbanhelper-go/internal/web"
)

func TestEndToEndBanWaveAndWebAPI(t *testing.T) {
	var (
		qbMu        sync.Mutex
		bannedPrefs string
	)

	// Mock qBittorrent server compatible with reference-pbh/test/fakeqb.py
	fakeQB := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v2/app/version":
			_, _ = w.Write([]byte("v5.1.1.10"))
		case "/api/v2/torrents/info":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"hash":       "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
					"name":       "ubuntu-24.04.iso",
					"total_size": 100_000_000,
					"size":       100_000_000,
					"progress":   1.0,
					"private":    false,
					"state":      "uploading",
				},
			})
		case "/api/v2/sync/torrentPeers":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"full_update": true,
				"peers": map[string]any{
					"203.0.113.10:51413": map[string]any{
						"ip":             "203.0.113.10",
						"port":           51413,
						"peer_id_client": "-HP0001-abcdef",
						"client":         "qBittorrent/4.6.0",
						"progress":       0.5,
						"uploaded":       1_000_000,
					},
					"203.0.113.20:6881": map[string]any{
						"ip":             "203.0.113.20",
						"port":           6881,
						"peer_id_client": "-qB4600-xyz",
						"client":         "pcdn-filler/1.0",
						"progress":       0.2,
						"uploaded":       500_000,
					},
					"203.0.113.30:6882": map[string]any{
						// Progress cheat: uploaded 40MB of 100MB (40%) while reporting 5% progress (diff 35% > 10%)
						"ip":             "203.0.113.30",
						"port":           6882,
						"peer_id_client": "-TR4000-good",
						"client":         "Transmission 4.0",
						"progress":       0.05,
						"uploaded":       40_000_000,
					},
					"203.0.113.40:6883": map[string]any{
						// Caught by custom Expr rule (client contains "BadBot")
						"ip":             "203.0.113.40",
						"port":           6883,
						"peer_id_client": "-XX0001-123",
						"client":         "BadBot/9.9",
						"progress":       0.5,
						"uploaded":       100_000,
					},
					"192.168.1.50:51413": map[string]any{
						// LAN IP in ignore-peers-from-addresses -> must NOT be banned even with -HP peer id
						"ip":             "192.168.1.50",
						"port":           51413,
						"peer_id_client": "-HP0001-lan",
						"client":         "pcdn-filler/1.0",
						"progress":       0.0,
						"uploaded":       90_000_000,
					},
					"198.51.100.5:51413": map[string]any{
						// Normal healthy peer -> must NOT be banned
						"ip":             "198.51.100.5",
						"port":           51413,
						"peer_id_client": "-qB4650-normal",
						"client":         "qBittorrent/4.6.5",
						"progress":       0.5,
						"uploaded":       20_000_000,
					},
				},
			})
		case "/api/v2/app/setPreferences":
			_ = r.ParseForm()
			var prefs map[string]string
			_ = json.Unmarshal([]byte(r.FormValue("json")), &prefs)
			qbMu.Lock()
			bannedPrefs = prefs["banned_IPs"]
			qbMu.Unlock()
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	defer fakeQB.Close()

	// Setup temp dir, SQLite store, config, downloader manager, and rules.
	tmpDir := t.TempDir()
	dbPath := filepath.Join(tmpDir, "peerbanhelper.db")
	store, err := storage.OpenSQLite(dbPath)
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer store.Close()

	mainCfg := config.DefaultMainConfig()
	mainCfg.Downloaders = []config.DownloaderSettings{
		{
			ID:       "qb-main",
			Name:     "Test qBittorrent",
			Type:     "qbittorrent",
			Endpoint: fakeQB.URL,
		},
	}

	profileCfg := config.DefaultProfileConfig()
	profileCfg.Module.ExpressionRule.Scripts = []config.ExpressionScript{
		{
			Name:    "block-badbot",
			Enabled: true,
			Source:  `peer.ClientName contains "BadBot"`,
		},
	}

	dlMgr := downloader.NewManager()
	defer dlMgr.Close()
	dlMgr.RegisterFactory("qbittorrent", qbittorrent.New)
	if err := dlMgr.LoadFromConfig(mainCfg.Downloaders); err != nil {
		t.Fatalf("LoadFromConfig: %v", err)
	}

	globalDur := profileCfg.GlobalBanDuration()
	peerIDRule, err := rule.NewPeerIDBlacklist(profileCfg.Module.PeerIDBlacklist, globalDur)
	if err != nil {
		t.Fatalf("NewPeerIDBlacklist: %v", err)
	}
	clientRule, err := rule.NewClientNameBlacklist(profileCfg.Module.ClientNameBlacklist, globalDur)
	if err != nil {
		t.Fatalf("NewClientNameBlacklist: %v", err)
	}
	ipRule := rule.NewIPBlackList(profileCfg.Module.IPBlackList, globalDur)
	pcbRule := rule.NewProgressCheatBlocker(profileCfg.Module.ProgressCheatBlocker, globalDur)
	exprRule, err := rule.NewExpressionRule(profileCfg.Module.ExpressionRule, globalDur)
	if err != nil {
		t.Fatalf("NewExpressionRule: %v", err)
	}

	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	logBroker := web.NewLogBroker(50)
	engine := banpipeline.NewEngine(
		logger,
		dlMgr,
		store,
		profileCfg,
		[]rule.RuleModule{peerIDRule, clientRule, ipRule, pcbRule, exprRule},
		true,
		func(level, msg string) { logBroker.Publish(level, msg) },
	)

	// Run one BanWave!
	engine.RunBanWave(context.Background())

	if got := engine.BanList().Len(); got != 4 {
		t.Fatalf("expected 4 banned peers, got %d", got)
	}

	qbMu.Lock()
	gotPrefs := bannedPrefs
	qbMu.Unlock()
	for _, wantIP := range []string{"203.0.113.10", "203.0.113.20", "203.0.113.30", "203.0.113.40"} {
		if !strings.Contains(gotPrefs, wantIP) {
			t.Errorf("expected qBittorrent banned_IPs to contain %s, got:\n%s", wantIP, gotPrefs)
		}
	}
	for _, skipIP := range []string{"192.168.1.50", "198.51.100.5"} {
		if strings.Contains(gotPrefs, skipIP) {
			t.Errorf("expected qBittorrent banned_IPs NOT to contain %s, got:\n%s", skipIP, gotPrefs)
		}
	}

	// Verify persistence in SQLite banlist & history tables.
	reloaded, err := store.LoadBanList(context.Background(), time.Now())
	if err != nil {
		t.Fatalf("LoadBanList: %v", err)
	}
	if len(reloaded) != 4 {
		t.Fatalf("expected 4 persisted active bans, got %d", len(reloaded))
	}
	logs, total, err := store.QueryBanLogs(context.Background(), 1, 20)
	if err != nil {
		t.Fatalf("QueryBanLogs: %v", err)
	}
	if total != 4 || len(logs) != 4 {
		t.Fatalf("expected 4 ban history logs, got total=%d len=%d", total, len(logs))
	}

	// Verify WebUI HTTP API: OOBE -> Auth -> Bans -> Logs -> Blocklist.
	webSrv := web.NewServer(mainCfg, tmpDir, dlMgr, engine, store, logBroker)
	apiServer := httptest.NewServer(webSrv.Handler())
	defer apiServer.Close()

	// 1. Before OOBE, /api/bans returns 403.
	resp, err := http.Get(apiServer.URL + "/api/bans")
	if err != nil {
		t.Fatalf("GET /api/bans: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 before OOBE, got %d", resp.StatusCode)
	}

	// 2. Initialize via /api/oobe/init.
	initResp, err := http.Post(apiServer.URL+"/api/oobe/init", "application/json", bytes.NewBufferString(`{"token":"secret-token"}`))
	if err != nil {
		t.Fatalf("POST /api/oobe/init: %v", err)
	}
	_ = initResp.Body.Close()
	if initResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on OOBE init, got %d", initResp.StatusCode)
	}

	// 3. Query /api/bans with Bearer token.
	req, _ := http.NewRequest(http.MethodGet, apiServer.URL+"/api/bans", nil)
	req.Header.Set("Authorization", "Bearer secret-token")
	bansResp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET /api/bans authed: %v", err)
	}
	defer bansResp.Body.Close()
	if bansResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on /api/bans, got %d", bansResp.StatusCode)
	}
	var stdResp struct {
		Success bool `json:"success"`
		Data    struct {
			Total   int              `json:"total"`
			Results []map[string]any `json:"results"`
		} `json:"data"`
	}
	if err := json.NewDecoder(bansResp.Body).Decode(&stdResp); err != nil {
		t.Fatalf("decode /api/bans: %v", err)
	}
	if !stdResp.Success || stdResp.Data.Total != 4 || len(stdResp.Data.Results) != 4 {
		t.Fatalf("expected success=true and 4 active bans, got success=%v total=%d len=%d", stdResp.Success, stdResp.Data.Total, len(stdResp.Data.Results))
	}

	// 4. Verify plain P2P blocklist endpoint for Transmission.
	blResp, err := http.Get(apiServer.URL + "/blocklist/p2p-plain-format")
	if err != nil {
		t.Fatalf("GET /blocklist/p2p-plain-format: %v", err)
	}
	blBody, _ := io.ReadAll(blResp.Body)
	_ = blResp.Body.Close()
	if !strings.Contains(string(blBody), "PeerBanHelper:203.0.113.10-203.0.113.10") {
		t.Fatalf("unexpected blocklist output:\n%s", string(blBody))
	}
}

func TestTransmissionRPCHandshakeAndFetch(t *testing.T) {
	var blocklistUpdated bool
	fakeTR := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Transmission-Session-Id") != "tr-sid-123" {
			w.Header().Set("X-Transmission-Session-Id", "tr-sid-123")
			w.WriteHeader(http.StatusConflict)
			return
		}
		var req struct {
			Method string `json:"method"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		switch req.Method {
		case "session-get":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{"version": "4.1.0"}})
		case "torrent-get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"torrents": []map[string]any{
						{
							"id":          1,
							"hashString":  "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
							"name":        "debian.iso",
							"totalSize":   500_000_000,
							"percentDone": 1.0,
							"status":      6,
							"peers": []map[string]any{
								{"address": "198.51.100.77", "port": 51413, "clientName": "Xunlei", "progress": 0.1},
							},
						},
					},
				},
			})
		case "session-set":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{}})
		case "blocklist-update":
			blocklistUpdated = true
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{"blocklist-size": 1}})
		}
	}))
	defer fakeTR.Close()

	dl, err := transmission.New(config.DownloaderSettings{
		ID:       "tr-1",
		Name:     "Test Transmission",
		Type:     "transmission",
		Endpoint: fakeTR.URL,
	}, "http://127.0.0.1:9898/blocklist/p2p-plain-format")
	if err != nil {
		t.Fatalf("transmission.New: %v", err)
	}
	defer dl.Close()

	ctx := context.Background()
	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login: %v", err)
	}
	torrents, err := dl.ListTorrents(ctx)
	if err != nil || len(torrents) != 1 {
		t.Fatalf("ListTorrents: err=%v len=%d", err, len(torrents))
	}
	peers, err := dl.ListPeers(ctx, torrents[0])
	if err != nil || len(peers) != 1 || peers[0].ClientName != "Xunlei" {
		t.Fatalf("ListPeers: err=%v peers=%+v", err, peers)
	}
	if err := dl.SetBanList(ctx, nil, nil, nil); err != nil || !blocklistUpdated {
		t.Fatalf("SetBanList: err=%v updated=%v", err, blocklistUpdated)
	}
}
