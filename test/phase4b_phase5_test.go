package test

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
	"github.com/PBH-BTN/peerbanhelper-go/internal/nat"
	"github.com/PBH-BTN/peerbanhelper-go/internal/plus"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
	"github.com/PBH-BTN/peerbanhelper-go/internal/web"
)

func TestPhase4BAndPhase5Subsystems(t *testing.T) {
	ctx := context.Background()
	tmpDir := t.TempDir()

	// 1. Storage Monitoring: traffic_journal_v3 counter reset + alerts + ranks + trends
	store, err := storage.OpenSQLite(filepath.Join(tmpDir, "pbh.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer store.Close()
	if err := store.EnsureMonitoringSchema(ctx); err != nil {
		t.Fatalf("EnsureMonitoringSchema: %v", err)
	}

	now := time.Now().UTC()
	if err := store.RecordTrafficSample(ctx, "qb-1", now, 1000, 500); err != nil {
		t.Fatalf("RecordTrafficSample 1: %v", err)
	}
	if err := store.RecordTrafficSample(ctx, "qb-1", now, 2500, 1200); err != nil {
		t.Fatalf("RecordTrafficSample 2: %v", err)
	}
	buckets, err := store.QueryTraffic(ctx, now.Add(-2*time.Hour), now.Add(time.Hour))
	if err != nil || len(buckets) != 1 || buckets[0].DataUploaded != 1500 || buckets[0].DataDownloaded != 700 {
		t.Fatalf("unexpected traffic buckets: err=%v buckets=%+v", err, buckets)
	}

	alertID, err := store.CreateAlert(ctx, "WARN", "dl-offline", "Downloader Offline", "qb-1 unreachable")
	if err != nil || alertID <= 0 {
		t.Fatalf("CreateAlert: err=%v id=%d", err, alertID)
	}
	alerts, err := store.ListAlerts(ctx, true)
	if err != nil || len(alerts) != 1 {
		t.Fatalf("ListAlerts: err=%v len=%d", err, len(alerts))
	}
	if err := store.DismissAlert(ctx, alertID); err != nil {
		t.Fatalf("DismissAlert: %v", err)
	}
	alertsAfter, _ := store.ListAlerts(ctx, true)
	if len(alertsAfter) != 0 {
		t.Fatalf("expected 0 unread alerts after dismiss, got %d", len(alertsAfter))
	}

	// 2. GeoIP2 graceful fallback when MMDB not present
	geoMgr := ipdb.NewManager(filepath.Join(tmpDir, "geoip"))
	defer geoMgr.Close()
	if info := geoMgr.Lookup(netip.MustParseAddr("8.8.8.8")); info != nil {
		t.Fatalf("expected nil GeoInfo without MMDB loaded, got %+v", info)
	}

	// 3. BTN protocol sync & BtnNetworkOnline rule check
	var btnSubmitted bool
	var btnSrv *httptest.Server
	btnSrv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/config":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 2,
				"max_protocol_version": 2,
				"ability": map[string]any{
					"rules":       map[string]any{"endpoint": btnSrv.URL + "/rules", "interval": 600000},
					"submit_bans": map[string]any{"endpoint": btnSrv.URL + "/submit", "interval": 600000},
				},
			})
		case "/rules":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"version":     "2026.12.23",
				"ip":          []string{"198.51.100.0/24"},
				"peer_id":     []string{"-BTN99"},
				"client_name": []string{"CloudLeecher"},
			})
		case "/submit":
			btnSubmitted = true
			w.WriteHeader(http.StatusOK)
		}
	}))
	defer btnSrv.Close()

	btnClient := btn.NewClient(btn.Config{
		Enabled:   true,
		Submit:    true,
		ConfigURL: btnSrv.URL + "/config",
		AppID:     "app1",
		AppSecret: "sec1",
	})
	if err := btnClient.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("BTN SyncConfigAndRules: %v", err)
	}
	btnRule := btn.NewOnlineRule(btnClient, time.Hour)
	if res := btnRule.Check(ctx, "qb-1", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("198.51.100.55")}); res.Action != domain.ActionBan {
		t.Fatalf("BTN cloud IP rule expected BAN, got %s", res.Action)
	}
	if err := btnClient.SubmitBans(ctx, []domain.BanMetadata{{Context: "Test"}}); err != nil || !btnSubmitted {
		t.Fatalf("BTN SubmitBans failed: err=%v submitted=%v", err, btnSubmitted)
	}

	// 4. Push Webhook delivery
	var webhookHit bool
	whSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		webhookHit = true
		w.WriteHeader(http.StatusOK)
	}))
	defer whSrv.Close()
	pushDisp := push.NewDispatcher([]push.ChannelConfig{
		{Name: "wh", Type: "webhook", Enabled: true, URL: whSrv.URL},
	})
	if errs := pushDisp.SendAll(ctx, "Alert", "Test body"); len(errs) != 0 || !webhookHit {
		t.Fatalf("Push webhook failed: errs=%v hit=%v", errs, webhookHit)
	}

	// 5. STUN RFC 5389 packet round-trip codec
	reqPkt, txID, err := nat.BuildBindingRequest()
	if err != nil || len(reqPkt) != 20 {
		t.Fatalf("BuildBindingRequest: err=%v len=%d", err, len(reqPkt))
	}
	// Craft a valid XOR-MAPPED-ADDRESS response for 203.0.113.42:54321
	respPkt := make([]byte, 32)
	binary.BigEndian.PutUint16(respPkt[0:2], 0x0101)
	binary.BigEndian.PutUint16(respPkt[2:4], 12)
	binary.BigEndian.PutUint32(respPkt[4:8], 0x2112A442)
	copy(respPkt[8:20], txID[:])
	binary.BigEndian.PutUint16(respPkt[20:22], 0x0020) // XOR-MAPPED-ADDRESS
	binary.BigEndian.PutUint16(respPkt[22:24], 8)
	respPkt[25] = 0x01 // IPv4
	binary.BigEndian.PutUint16(respPkt[26:28], 54321^0x2112)
	ipBytes := [4]byte{203, 0, 113, 42}
	cookie := [4]byte{0x21, 0x12, 0xA4, 0x42}
	for i := 0; i < 4; i++ {
		respPkt[28+i] = ipBytes[i] ^ cookie[i]
	}
	mapped, err := nat.ParseBindingResponse(respPkt, txID)
	if err != nil || mapped.String() != "203.0.113.42:54321" {
		t.Fatalf("ParseBindingResponse: err=%v mapped=%v", err, mapped)
	}

	// 6. PBH Plus local free license
	plusMgr := plus.NewManager(nil)
	if plusMgr.IsActivated() {
		t.Fatalf("expected PBH Plus inactive initially")
	}
	plusMgr.ActivateLocalLicense("Tester")
	if !plusMgr.IsActivated() {
		t.Fatalf("expected PBH Plus active after local license")
	}

	// 7. Embedded WebUI SPA fallback & new API routes
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok-phase5"
	dlMgr := downloader.NewManager()
	engine := banpipeline.NewEngine(slog.New(slog.NewTextHandler(io.Discard, nil)), dlMgr, store, config.DefaultProfileConfig(), nil, true, nil)
	webSrv := web.NewServer(mainCfg, tmpDir, dlMgr, engine, store, web.NewLogBroker(20), web.OptionalServices{
		BTN:  btnClient,
		Push: pushDisp,
		NAT:  nat.NewManager(true),
		Plus: plusMgr,
	})
	ts := httptest.NewServer(webSrv.Handler())
	defer ts.Close()

	// SPA deep link fallback returns HTML
	spaResp, err := http.Get(ts.URL + "/dashboard/banlist")
	if err != nil {
		t.Fatalf("GET SPA route: %v", err)
	}
	spaBody, _ := io.ReadAll(spaResp.Body)
	_ = spaResp.Body.Close()
	if spaResp.StatusCode != http.StatusOK || !strings.Contains(string(spaBody), "PeerBanHelper-Go") {
		t.Fatalf("expected embedded SPA HTML, got status=%d body=%s", spaResp.StatusCode, string(spaBody))
	}

	// Authenticated Phase 4B/5 endpoints
	for _, ep := range []string{"/api/alerts", "/api/bans/ranks", "/api/chart/traffic", "/api/statistic/analysis/banTrends", "/api/modules/btn", "/api/plus/status", "/api/autostun/status"} {
		req, _ := http.NewRequest(http.MethodGet, ts.URL+ep, nil)
		req.Header.Set("Authorization", "Bearer tok-phase5")
		r, err := http.DefaultClient.Do(req)
		if err != nil || r.StatusCode != http.StatusOK {
			t.Fatalf("GET %s failed: err=%v status=%v", ep, err, r)
		}
		_ = r.Body.Close()
	}

	// Push test endpoint
	pushReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/push/test", bytes.NewBufferString(`{"name":"t","type":"webhook","enabled":true,"url":"`+whSrv.URL+`"}`))
	pushReq.Header.Set("Authorization", "Bearer tok-phase5")
	pr, err := http.DefaultClient.Do(pushReq)
	if err != nil || pr.StatusCode != http.StatusOK {
		t.Fatalf("POST /api/push/test failed: err=%v", err)
	}
	_ = pr.Body.Close()
}
