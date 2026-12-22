package web

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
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
	"github.com/PBH-BTN/peerbanhelper-go/internal/pow"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)


type extMockDL struct {
	id   string
	name string
}

func (d *extMockDL) ID() string                                                      { return d.id }
func (d *extMockDL) Name() string                                                    { return d.name }
func (d *extMockDL) Type() string                                                    { return "fake" }
func (d *extMockDL) Endpoint() string                                                { return "http://127.0.0.1" }
func (d *extMockDL) Features() domain.FeatureFlag                               { return 0 }
func (d *extMockDL) Login(context.Context) error                                     { return nil }
func (d *extMockDL) ListTorrents(context.Context) ([]domain.Torrent, error)          { return []domain.Torrent{{ID: "t1", Hash: "h123", Name: "Debian", Size: 1024}}, nil }
func (d *extMockDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error){ return []domain.Peer{{Address: netip.MustParseAddr("203.0.113.9"), Port: 6881}}, nil }
func (d *extMockDL) SetBanList(context.Context, []netip.Prefix, []domain.BanMetadata, []domain.BanMetadata) error { return nil }
func (d *extMockDL) Stats(context.Context) (domain.DownloaderStats, error)           { return domain.DownloaderStats{}, nil }
func (d *extMockDL) IgnorePrivate() bool { return false }
func (d *extMockDL) Paused() bool { return false }
func (d *extMockDL) Close() error                                                    { return nil }

func TestExtendedWebAPIRoutesAllControllers(t *testing.T) {
	ctx := context.Background()
	dataDir := t.TempDir()
	_, _ = config.LoadOrCreateMain(dataDir)
	prof, _ := config.LoadOrCreateProfile(dataDir)

	st, err := storage.OpenSQLite(filepath.Join(dataDir, "test.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()

	_, _ = st.CreateAlert(ctx, "WARN", "id1", "Title", "Body")
	_, _ = st.UpsertTorrent(ctx, domain.Torrent{Hash: "h123", Name: "Debian", Size: 1024})
	_ = st.UpsertPeerRecord(ctx, storage.PeerRecord{Address: "203.0.113.9", Port: 6881, Downloader: "d1", ClientName: "qB"})
	now := domain.EpochMillis(time.Now())
	later := domain.EpochMillis(time.Now().Add(time.Hour))
	_ = st.RecordBanHistory(ctx, domain.BanMetadata{
		Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.9", Port: 6881}},
		Torrent: domain.TorrentSummary{Hash: "h123", Name: "Debian", Size: 1024},
		Downloader: domain.DownloaderRef{ID: "d1", Name: "Fake"}, BanAt: now, UnbanAt: later,
		Context: "test", RuleName: "r1", Description: "desc",
	})

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("fake", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &extMockDL{id: cfg.ID, name: cfg.Name}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "d1", Name: "Fake", Type: "fake"})

	eng := banpipeline.NewEngine(nil, dlMgr, st, prof, nil, false, nil)
	eng.BanList().Add(netip.MustParsePrefix("203.0.113.9/32"), domain.BanMetadata{
		Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.9", Port: 6881}},
		BanAt: now, UnbanAt: later,
	})

	btnSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/cfg":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20, "max_protocol_version": 24,
				"ability": map[string]any{
					"ip_query": map[string]any{
						"endpoint":                "http://" + r.Host + "/ip/{ip}",
						"iframe_endpoint":         "http://" + r.Host + "/iframe/{ip}",
						"lookup_endpoint":         "http://" + r.Host + "/lookup",
						"comment_counts_endpoint": "http://" + r.Host + "/counts",
					},
				},
			})
		case "/lookup":
			_ = json.NewEncoder(w).Encode(map[string]any{"203.0.113.9": true})
		case "/counts":
			_ = json.NewEncoder(w).Encode(map[string]int64{"203.0.113.9": 2})
		default:
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
		}
	}))
	defer btnSrv.Close()
	btnClient := btn.NewClient(btn.Config{Enabled: true, ConfigURL: btnSrv.URL + "/cfg", AppID: "a", AppSecret: "b"})
	_ = btnClient.SyncConfigAndRules(ctx)

	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "secret"
	reloaded := false
	srv := NewServer(mainCfg, dataDir, dlMgr, eng, st, NewLogBroker(10), OptionalServices{
		BTN:      btnClient,
		Push:     push.NewDispatcher(nil),
		Profile:  prof,
		OnReload: func() error { reloaded = true; return nil },
	})

	do := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer secret")
		req.Header.Set("Content-Type", "application/json")
		rr := httptest.NewRecorder()
		srv.Handler().ServeHTTP(rr, req)
		return rr
	}

	// 1. Blocklists
	if rr := do("GET", "/blocklist/ip", ""); rr.Code != 200 || !strings.Contains(rr.Body.String(), "203.0.113.9") {
		t.Fatalf("blocklist/ip: %d %s", rr.Code, rr.Body.String())
	}
	if rr := do("GET", "/blocklist/dat-emule", ""); rr.Code != 200 || !strings.Contains(rr.Body.String(), "203.000.113.009") {
		t.Fatalf("blocklist/dat-emule: %d %s", rr.Code, rr.Body.String())
	}

	// 2. Alerts GET & DELETE
	if rr := do("GET", "/api/alert/1", ""); rr.Code != 200 {
		t.Fatalf("GET alert: %d", rr.Code)
	}
	if rr := do("DELETE", "/api/alert/1", ""); rr.Code != 200 {
		t.Fatalf("DELETE alert: %d", rr.Code)
	}

	// 3. AutoSTUN
	if rr := do("GET", "/api/autostun/config", ""); rr.Code != 200 {
		t.Fatalf("autostun config get: %d", rr.Code)
	}
	if rr := do("PUT", "/api/autostun/config", `{"enabled":true}`); rr.Code != 200 {
		t.Fatalf("autostun config set: %d", rr.Code)
	}
	for _, ep := range []struct{ m, p string }{
		{"POST", "/api/autostun/refreshNatType"},
		{"POST", "/api/autostun/restart"},
		{"GET", "/api/autostun/tunnels"},
		{"GET", "/api/autostun/tunnel/d1/info"},
		{"GET", "/api/autostun/tunnel/d1/connections"},
	} {
		if rr := do(ep.m, ep.p, ""); rr.Code != 200 {
			t.Fatalf("%s %s: %d", ep.m, ep.p, rr.Code)
		}
	}

	// 4. Tasks SSE (cancel immediately after first snapshot)
	sseCtx, sseCancel := context.WithTimeout(ctx, 50*time.Millisecond)
	defer sseCancel()
	sseReq := httptest.NewRequest("GET", "/api/tasks/live", nil).WithContext(sseCtx)
	sseReq.Header.Set("Authorization", "Bearer secret")
	sseRR := httptest.NewRecorder()
	srv.Handler().ServeHTTP(sseRR, sseReq)
	if !strings.Contains(sseRR.Body.String(), "event: tasks") {
		t.Fatalf("tasks/live SSE missing event: %s", sseRR.Body.String())
	}

	// 5. Charts & Metrics
	for _, p := range []string{
		"/api/chart/clientAnalyse", "/api/chart/geoIpInfo", "/api/chart/sessionAnalyse",
		"/api/chart/sessionBetween", "/api/chart/sessionDayBucket", "/api/chart/trend",
		"/api/statistic/analysis/date", "/api/statistic/analysis/field",
	} {
		if rr := do("GET", p, ""); rr.Code != 200 {
			t.Fatalf("GET %s: %d", p, rr.Code)
		}
	}

	// 6. Downloaders
	if rr := do("POST", "/api/downloaders/scan", `{"host":"127.0.0.1","ports":[1]}`); rr.Code != 200 {
		t.Fatalf("scan: %d", rr.Code)
	}
	if rr := do("GET", "/api/downloaders/d1/status", ""); rr.Code != 200 {
		t.Fatalf("dl status: %d", rr.Code)
	}
	if rr := do("GET", "/api/downloaders/d1/torrents", ""); rr.Code != 200 {
		t.Fatalf("dl torrents: %d", rr.Code)
	}
	if rr := do("PATCH", "/api/downloaders/d1", `{"name":"Fake2","type":"fake"}`); rr.Code != 200 {
		t.Fatalf("dl patch: %d", rr.Code)
	}

	// 7. General
	if rr := do("GET", "/api/general/global", ""); rr.Code != 200 {
		t.Fatalf("global get: %d", rr.Code)
	}
	if rr := do("PATCH", "/api/general/global", `{"globalPaused":true}`); rr.Code != 200 {
		t.Fatalf("global patch: %d", rr.Code)
	}
	if rr := do("GET", "/api/general/checkModuleAvailable?moduleName=btn", ""); rr.Code != 200 {
		t.Fatalf("checkModuleAvailable: %d", rr.Code)
	}
	if rr := do("POST", "/api/general/refreshNatStatus", ""); rr.Code != 200 {
		t.Fatalf("refreshNatStatus: %d", rr.Code)
	}
	if rr := do("POST", "/api/general/reload", ""); rr.Code != 200 || !reloaded {
		t.Fatalf("reload: %d reloaded=%v", rr.Code, reloaded)
	}
	if rr := do("POST", "/api/general/shutdown", ""); rr.Code != 200 {
		t.Fatalf("shutdown: %d", rr.Code)
	}
	if rr := do("GET", "/api/general/stacktrace", ""); rr.Code != 200 {
		t.Fatalf("stacktrace: %d", rr.Code)
	}
	if rr := do("GET", "/api/general/heapdump", ""); rr.Code != 200 {
		t.Fatalf("heapdump: %d", rr.Code)
	}
	if rr := do("GET", "/api/general/config.yml", ""); rr.Code != 200 {
		t.Fatalf("get raw config.yml: %d", rr.Code)
	}
	if rr := do("PUT", "/api/general/config.yml", "# updated\nlanguage: zh_CN\n"); rr.Code != 200 {
		t.Fatalf("put raw config.yml: %d", rr.Code)
	}

	// 8. Laboratory
	if rr := do("GET", "/api/laboratory/config", ""); rr.Code != 200 {
		t.Fatalf("lab config get: %d", rr.Code)
	}
	if rr := do("PUT", "/api/laboratory/config", `{"labEnabled":true}`); rr.Code != 200 {
		t.Fatalf("lab config put: %d", rr.Code)
	}
	if rr := do("GET", "/api/laboratory/experiments", ""); rr.Code != 200 {
		t.Fatalf("lab experiments: %d", rr.Code)
	}
	if rr := do("PUT", "/api/laboratory/experiment/sqlite_vacuum", `{"activated":false}`); rr.Code != 200 {
		t.Fatalf("lab exp put: %d", rr.Code)
	}
	if rr := do("GET", "/api/laboratory/isExperimentActivated?id=sqlite_vacuum", ""); rr.Code != 200 {
		t.Fatalf("lab isActivated: %d", rr.Code)
	}

	// 9. OOBE
	if rr := do("POST", "/api/oobe/testDatabaseConfig", `{}`); rr.Code != 200 {
		t.Fatalf("oobe testDatabaseConfig: %d", rr.Code)
	}

	// 10. Peer
	for _, ep := range []struct{ m, p, b string }{
		{"GET", "/api/peer/info/203.0.113.9", ""},
		{"GET", "/api/peer/accessHistory/203.0.113.9", ""},
		{"GET", "/api/peer/banHistory/203.0.113.9", ""},
		{"GET", "/api/peer/btnQuery/203.0.113.9", ""},
		{"GET", "/api/peer/btnQueryIframe/203.0.113.9", ""},
		{"POST", "/api/peer/btnLookup", `{"ips":["203.0.113.9"]}`},
		{"POST", "/api/peer/btnCommentCounts", `{"ips":["203.0.113.9"]}`},
	} {
		if rr := do(ep.m, ep.p, ep.b); rr.Code != 200 {
			t.Fatalf("%s %s: %d %s", ep.m, ep.p, rr.Code, rr.Body.String())
		}
	}

	// 11. PBH Plus + PoW Captcha end-to-end
	if rr := do("GET", "/api/pbhplus/status", ""); rr.Code != 200 {
		t.Fatalf("pbhplus status: %d", rr.Code)
	}
	capRR := do("GET", "/api/pbhplus/claimRenewFreeLicenseCaptcha", "")
	if capRR.Code != 200 {
		t.Fatalf("captcha: %d", capRR.Code)
	}
	var capResp struct {
		Data struct {
			ID              string `json:"id"`
			ChallengeBase64 string `json:"challengeBase64"`
			DifficultyBits  int    `json:"difficultyBits"`
		} `json:"data"`
	}
	_ = json.Unmarshal(capRR.Body.Bytes(), &capResp)
	chBytes, _ := base64.StdEncoding.DecodeString(capResp.Data.ChallengeBase64)
	nonce := pow.Solve(chBytes, capResp.Data.DifficultyBits)
	renewBody, _ := json.Marshal(map[string]string{
		"captchaId":   capResp.Data.ID,
		"nonceBase64": base64.StdEncoding.EncodeToString(nonce),
	})
	if rr := do("POST", "/api/pbhplus/renewFreeLicense", string(renewBody)); rr.Code != 200 {
		t.Fatalf("renewFreeLicense: %d %s", rr.Code, rr.Body.String())
	}
	if rr := do("PUT", "/api/pbhplus/key", `{"key":"demo"}`); rr.Code != 200 {
		t.Fatalf("plus key put: %d", rr.Code)
	}
	if rr := do("DELETE", "/api/pbhplus/key", ""); rr.Code != 200 {
		t.Fatalf("plus key delete: %d", rr.Code)
	}

	// 12. Push CRUD
	if rr := do("PUT", "/api/push", `{"name":"p1","type":"webhook","enabled":true,"url":"http://127.0.0.1"}`); rr.Code != 200 {
		t.Fatalf("push put: %d", rr.Code)
	}
	if rr := do("GET", "/api/push", ""); rr.Code != 200 {
		t.Fatalf("push list: %d", rr.Code)
	}
	if rr := do("PATCH", "/api/push/p1", `{"name":"p1","type":"webhook","enabled":false}`); rr.Code != 200 {
		t.Fatalf("push patch: %d", rr.Code)
	}
	if rr := do("DELETE", "/api/push/p1", ""); rr.Code != 200 {
		t.Fatalf("push delete: %d", rr.Code)
	}

	// 13. Torrent
	for _, p := range []string{
		"/api/torrent", "/api/torrent/query?keyword=Debian",
		"/api/torrent/h123", "/api/torrent/h123/accessHistory", "/api/torrent/h123/banHistory",
	} {
		if rr := do("GET", p, ""); rr.Code != 200 {
			t.Fatalf("GET %s: %d", p, rr.Code)
		}
	}

	// 14. Utilities, RuleSub, EasterEgg, Plugins
	if rr := do("POST", "/api/utilities/replaceTracker", `{"from":"http://a","to":"http://b"}`); rr.Code != 200 {
		t.Fatalf("replaceTracker: %d", rr.Code)
	}
	if rr := do("PUT", "/api/sub/rule", `{"id":"s1","name":"List1","url":"https://example.com/1","enabled":true}`); rr.Code != 200 {
		t.Fatalf("sub put: %d", rr.Code)
	}
	if rr := do("GET", "/api/sub/rules", ""); rr.Code != 200 {
		t.Fatalf("sub list: %d", rr.Code)
	}
	if rr := do("GET", "/api/sub/rule/s1", ""); rr.Code != 200 {
		t.Fatalf("sub get: %d", rr.Code)
	}
	if rr := do("PATCH", "/api/sub/rule/s1", `{"enabled":false}`); rr.Code != 200 {
		t.Fatalf("sub toggle: %d", rr.Code)
	}
	if rr := do("POST", "/api/sub/rule/s1/update", ""); rr.Code != 200 {
		t.Fatalf("sub update: %d", rr.Code)
	}
	if rr := do("POST", "/api/sub/rules/update", ""); rr.Code != 200 {
		t.Fatalf("sub update all: %d", rr.Code)
	}
	if rr := do("GET", "/api/sub/logs", ""); rr.Code != 200 {
		t.Fatalf("sub logs: %d", rr.Code)
	}
	if rr := do("GET", "/api/sub/logs/s1", ""); rr.Code != 200 {
		t.Fatalf("sub logs s1: %d", rr.Code)
	}
	if rr := do("GET", "/api/sub/interval", ""); rr.Code != 200 {
		t.Fatalf("sub interval get: %d", rr.Code)
	}
	if rr := do("PATCH", "/api/sub/interval", `{"checkInterval":3600000}`); rr.Code != 200 {
		t.Fatalf("sub interval set: %d", rr.Code)
	}
	if rr := do("DELETE", "/api/sub/rule/s1", ""); rr.Code != 200 {
		t.Fatalf("sub delete: %d", rr.Code)
	}
	if rr := do("GET", "/api/egg", ""); rr.Code != 200 || !bytes.Contains(rr.Body.Bytes(), []byte("PeerBanHelper-Go")) {
		t.Fatalf("egg: %d", rr.Code)
	}
	if rr := do("GET", "/api/plugins", ""); rr.Code != 200 {
		t.Fatalf("plugins list: %d", rr.Code)
	}
	if rr := do("POST", "/api/plugins/operate", `{}`); rr.Code != 200 {
		t.Fatalf("plugins operate: %d", rr.Code)
	}
}

func TestExtendedWebAPIEdgeAndErrorBranches(t *testing.T) {
	ctx := context.Background()
	dataDir := t.TempDir()
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"

	// 1. Minimal server with nil store/dlManager/engine/BTN/Push/NAT/Plus/Profile
	minSrv := NewServer(mainCfg, "", nil, nil, nil, NewLogBroker(5), OptionalServices{
		OnReload: func() error { return context.DeadlineExceeded },
	})
	doMin := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer tok")
		rr := httptest.NewRecorder()
		minSrv.Handler().ServeHTTP(rr, req)
		return rr
	}

	// Nil-safe & 400/404/503 branches
	checks := []struct {
		m, p, b string
		want    int
	}{
		{"GET", "/blocklist/ip", "", 200},
		{"GET", "/blocklist/dat-emule", "", 200},
		{"GET", "/api/alert/bad", "", 400},
		{"GET", "/api/alert/99", "", 404},
		{"DELETE", "/api/alert/bad", "", 400},
		{"DELETE", "/api/alert/99", "", 200},
		{"PUT", "/api/autostun/config", "{bad", 400},
		{"GET", "/api/chart/clientAnalyse", "", 200},
		{"GET", "/api/chart/sessionAnalyse", "", 200},
		{"PATCH", "/api/downloaders/d1", "{bad", 400},
		{"GET", "/api/downloaders/d1/status", "", 404},
		{"GET", "/api/downloaders/d1/torrents", "", 404},
		{"GET", "/api/downloaders/d1/torrent/t1/peers", "", 404},
		{"PATCH", "/api/general/global", "{bad", 400},
		{"POST", "/api/general/reload", "", 500},
		{"GET", "/api/general/evil.yml", "", 400},
		{"PUT", "/api/general/evil.yml", "x", 400},
		{"PUT", "/api/laboratory/config", "{bad", 400},
		{"PUT", "/api/laboratory/experiment/x", "{bad", 400},
		{"GET", "/api/peer/accessHistory/1.2.3.4", "", 200},
		{"GET", "/api/peer/btnQuery/1.2.3.4", "", 503},
		{"GET", "/api/peer/btnQueryIframe/1.2.3.4", "", 200},
		{"POST", "/api/peer/btnLookup", `{"ips":["1.2.3.4"]}`, 503},
		{"POST", "/api/peer/btnCommentCounts", `{"ips":["1.2.3.4"]}`, 200},
		{"PUT", "/api/pbhplus/key", `{}`, 400},
		{"POST", "/api/pbhplus/renewFreeLicense", "{bad", 400},
		{"POST", "/api/pbhplus/renewFreeLicense", `{"captchaId":"missing"}`, 400},
		{"GET", "/api/push", "", 200},
		{"PUT", "/api/push", "{bad", 400},
		{"PATCH", "/api/push/p1", "{bad", 400},
		{"GET", "/api/torrent", "", 200},
		{"GET", "/api/torrent/abc", "", 404},
		{"POST", "/api/utilities/replaceTracker", `{}`, 400},
		{"GET", "/api/sub/rules", "", 200},
		{"GET", "/api/sub/rule/missing", "", 404},
		{"PUT", "/api/sub/rule", "{bad", 400},
		{"PATCH", "/api/sub/rule/missing", "{bad", 400},
		{"PATCH", "/api/sub/rule/missing", `{"enabled":true}`, 404},
		{"DELETE", "/api/sub/rule/missing", "", 404},
		{"GET", "/api/sub/logs", "", 200},
		{"PATCH", "/api/sub/interval", `{"checkInterval":0}`, 400},
	}
	for _, c := range checks {
		if rr := doMin(c.m, c.p, c.b); rr.Code != c.want {
			t.Fatalf("%s %s: want %d got %d (%s)", c.m, c.p, c.want, rr.Code, rr.Body.String())
		}
	}

	// 2. Full server edge branches: downloader peers, missing torrent, BTN 502, push errors, PoW hex & bad solution, shutdown, config 404, CIDR blocklist
	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("fake", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &extMockDL{id: cfg.ID, name: cfg.Name}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "d1", Name: "Fake", Type: "fake"})

	eng := banpipeline.NewEngine(nil, dlMgr, nil, config.DefaultProfileConfig(), nil, false, nil)
	eng.BanList().Add(netip.MustParsePrefix("198.51.100.0/24"), domain.BanMetadata{
		Peer:  domain.PeerSummary{Address: domain.PeerAddressRef{IP: "198.51.100.1"}},
		BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(time.Now().Add(time.Hour)),
	})

	badBTNSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/cfg" {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20, "max_protocol_version": 24,
				"ability": map[string]any{
					"ip_query": map[string]any{
						"endpoint":                "http://" + r.Host + "/fail",
						"lookup_endpoint":         "http://" + r.Host + "/fail",
						"comment_counts_endpoint": "http://" + r.Host + "/fail",
					},
				},
			})
			return
		}
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer badBTNSrv.Close()
	badBTN := btn.NewClient(btn.Config{Enabled: true, ConfigURL: badBTNSrv.URL + "/cfg", AppID: "a", AppSecret: "b"})
	_ = badBTN.SyncConfigAndRules(ctx)

	prof := config.DefaultProfileConfig()
	shutCalled := make(chan struct{}, 1)
	fullSrv := NewServer(mainCfg, dataDir, dlMgr, eng, nil, NewLogBroker(5), OptionalServices{
		BTN:        badBTN,
		Push:       push.NewDispatcher(nil),
		Profile:    prof,
		OnShutdown: func() { shutCalled <- struct{}{} },
	})
	doFull := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer tok")
		rr := httptest.NewRecorder()
		fullSrv.Handler().ServeHTTP(rr, req)
		return rr
	}

	// CIDR blocklist
	if rr := doFull("GET", "/blocklist/ip", ""); !strings.Contains(rr.Body.String(), "198.51.100.0/24") {
		t.Fatalf("expected CIDR in blocklist/ip: %s", rr.Body.String())
	}
	// Downloader torrent peers hit & miss & missing downloader
	if rr := doFull("GET", "/api/downloaders/d1/torrent/t1/peers", ""); rr.Code != 200 {
		t.Fatalf("torrent peers hit: %d", rr.Code)
	}
	if rr := doFull("GET", "/api/downloaders/d1/torrent/missing/peers", ""); rr.Code != 404 {
		t.Fatalf("torrent peers miss: %d", rr.Code)
	}
	if rr := doFull("GET", "/api/downloaders/missing/status", ""); rr.Code != 404 {
		t.Fatalf("missing dl status: %d", rr.Code)
	}
	if rr := doFull("GET", "/api/downloaders/missing/torrents", ""); rr.Code != 404 {
		t.Fatalf("missing dl torrents: %d", rr.Code)
	}
	if rr := doFull("GET", "/api/downloaders/missing/torrent/t1/peers", ""); rr.Code != 404 {
		t.Fatalf("missing dl peers: %d", rr.Code)
	}
	if rr := doFull("PATCH", "/api/downloaders/d1", `{"name":"Bad","type":"unknown"}`); rr.Code != 400 {
		t.Fatalf("patch unknown type: %d", rr.Code)
	}
	// Missing raw config file -> 404
	if rr := doFull("GET", "/api/general/profile.yml", ""); rr.Code != 404 {
		t.Fatalf("missing profile.yml: %d", rr.Code)
	}
	// Shutdown callback invoked
	_ = doFull("POST", "/api/general/shutdown", "")
	select {
	case <-shutCalled:
	case <-time.After(time.Second):
		t.Fatal("OnShutdown not called")
	}
	// BTN 502 & bad JSON
	if rr := doFull("GET", "/api/peer/btnQuery/1.2.3.4", ""); rr.Code != 502 {
		t.Fatalf("btnQuery 502: %d", rr.Code)
	}
	if rr := doFull("POST", "/api/peer/btnLookup", "{bad"); rr.Code != 400 {
		t.Fatalf("btnLookup bad json: %d", rr.Code)
	}
	if rr := doFull("POST", "/api/peer/btnLookup", `{"ips":["1.2.3.4"]}`); rr.Code != 502 {
		t.Fatalf("btnLookup 502: %d", rr.Code)
	}
	if rr := doFull("POST", "/api/peer/btnCommentCounts", "{bad"); rr.Code != 400 {
		t.Fatalf("btnCommentCounts bad json: %d", rr.Code)
	}
	if rr := doFull("POST", "/api/peer/btnCommentCounts", `{"ips":["1.2.3.4"]}`); rr.Code != 502 {
		t.Fatalf("btnCommentCounts 502: %d", rr.Code)
	}
	// PoW wrong hex nonce -> 400
	capRR := doFull("GET", "/api/pbhplus/claimRenewFreeLicenseCaptcha", "")
	var capResp struct {
		Data struct {
			ID string `json:"id"`
		} `json:"data"`
	}
	_ = json.Unmarshal(capRR.Body.Bytes(), &capResp)
	if rr := doFull("POST", "/api/pbhplus/renewFreeLicense", `{"captchaId":"`+capResp.Data.ID+`","nonceHex":"zz"}`); rr.Code != 400 {
		t.Fatalf("bad hex nonce expected 400, got %d", rr.Code)
	}
	// Push duplicate/not-found errors
	if rr := doFull("PUT", "/api/push", `{"name":""}`); rr.Code != 400 {
		t.Fatalf("push empty name: %d", rr.Code)
	}
	if rr := doFull("PATCH", "/api/push/nope", `{"type":"webhook"}`); rr.Code != 404 {
		t.Fatalf("push patch nope: %d", rr.Code)
	}
	if rr := doFull("DELETE", "/api/push/nope", ""); rr.Code != 404 {
		t.Fatalf("push delete nope: %d", rr.Code)
	}
	// Sub upsert existing rule via POST /api/sub/rule/{ruleId}
	_ = doFull("POST", "/api/sub/rule/r1", `{"name":"N1","url":"https://a","enabled":true}`)
	if rr := doFull("POST", "/api/sub/rule/r1", `{"name":"N2","url":"https://b","enabled":false}`); rr.Code != 200 {
		t.Fatalf("sub update existing: %d", rr.Code)
	}
	// Live task broadcast during SSE
	sseCtx, sseCancel := context.WithTimeout(ctx, 120*time.Millisecond)
	defer sseCancel()
	go func() {
		time.Sleep(20 * time.Millisecond)
		fullSrv.opt.Tasks.Submit(ctx, "bg", func(_ context.Context, _ func(int64, int64, string)) error { return nil })
	}()
	sseReq := httptest.NewRequest("GET", "/api/tasks/live", nil).WithContext(sseCtx)
	sseReq.Header.Set("Authorization", "Bearer tok")
	fullSrv.Handler().ServeHTTP(httptest.NewRecorder(), sseReq)
}

type errMockDL struct{ extMockDL }

func (d *errMockDL) ListTorrents(context.Context) ([]domain.Torrent, error) {
	return nil, context.DeadlineExceeded
}
func (d *errMockDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) {
	return nil, context.DeadlineExceeded
}

type peerErrMockDL struct{ extMockDL }

func (d *peerErrMockDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) {
	return nil, context.DeadlineExceeded
}

func TestExtendedWebAPIStoreAndDownloaderErrors(t *testing.T) {
	dir := t.TempDir()
	st, err := storage.OpenSQLite(filepath.Join(dir, "closed.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	_ = st.Close() // closed DB triggers SQL error branches cleanly

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("errdl", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &errMockDL{extMockDL{id: cfg.ID, name: cfg.Name}}, nil
	})
	dlMgr.RegisterFactory("peererr", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &peerErrMockDL{extMockDL{id: cfg.ID, name: cfg.Name}}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "e1", Name: "E1", Type: "errdl"})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "e2", Name: "E2", Type: "peererr"})

	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	srv := NewServer(mainCfg, dir, dlMgr, nil, st, NewLogBroker(5), OptionalServices{
		NAT:  nil,
		Plus: nil,
	})
	do := func(m, p, b string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(m, p, strings.NewReader(b))
		req.Header.Set("Authorization", "Bearer tok")
		rr := httptest.NewRecorder()
		srv.Handler().ServeHTTP(rr, req)
		return rr
	}

	// Closed DB -> 500 error paths
	for _, p := range []string{
		"/api/chart/clientAnalyse",
		"/api/chart/sessionAnalyse",
		"/api/peer/accessHistory/1.2.3.4",
		"/api/torrent",
		"/api/sub/logs",
	} {
		if rr := do("GET", p, ""); rr.Code != 500 {
			t.Fatalf("closed DB %s: want 500 got %d", p, rr.Code)
		}
	}
	// Torrent detail not found on closed DB -> 404
	if rr := do("GET", "/api/torrent/missing", ""); rr.Code != 404 {
		t.Fatalf("torrent detail missing: %d", rr.Code)
	}
	// Downloader ListTorrents & ListPeers errors -> 502
	if rr := do("GET", "/api/downloaders/e1/torrents", ""); rr.Code != 502 {
		t.Fatalf("errdl torrents: %d", rr.Code)
	}
	if rr := do("GET", "/api/downloaders/e1/torrent/t1/peers", ""); rr.Code != 502 {
		t.Fatalf("errdl peers: %d", rr.Code)
	}
	if rr := do("GET", "/api/downloaders/e2/torrent/t1/peers", ""); rr.Code != 502 {
		t.Fatalf("peererr peers: %d", rr.Code)
	}
}
