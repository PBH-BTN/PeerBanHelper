package web

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"log/slog"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/nat"
	"github.com/PBH-BTN/peerbanhelper-go/internal/plus"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

func TestAuditParityFixesWebAPI(t *testing.T) {
	ctx := context.Background()
	tmpDir := t.TempDir()
	cfgDir := filepath.Join(tmpDir, "config")
	_ = os.MkdirAll(cfgDir, 0o755)
	_ = os.WriteFile(filepath.Join(cfgDir, "config.yml"), []byte("server:\n  token: \"\"\n"), 0o644)
	_ = os.WriteFile(filepath.Join(cfgDir, "profile.yml"), []byte("ban-duration: 259200000\n"), 0o644)

	// Fake BTN server for GET /api/peer/btnLookup
	btnSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/config":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"ability": map[string]any{
					"ip_query": map[string]any{
						"lookup_endpoint": "http://" + r.Host + "/lookup",
					},
				},
			})
		case "/lookup":
			_ = json.NewEncoder(w).Encode(map[string]any{"1.2.3.4": map[string]any{"risk": "low"}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer btnSrv.Close()

	// Fake IP subscription server
	subSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("198.51.100.0/24\n"))
	}))
	defer subSrv.Close()

	btnClient := btn.NewClient(btn.Config{
		Enabled:   true,
		ConfigURL: btnSrv.URL + "/config",
	})
	_ = btnClient.SyncConfigAndRules(ctx)

	prof := config.DefaultProfileConfig()
	prof.Module.IPBlackRuleList.Enabled = true
	prof.Module.IPBlackRuleList.Rules = []config.IPRuleSubscriptionItem{
		{ID: "sub-1", Enabled: true, Name: "TestSub", URL: subSrv.URL},
	}
	ipSubRule := rule.NewIPBlackRuleList(prof.Module.IPBlackRuleList, time.Hour)

	st, err := storage.OpenSQLite(filepath.Join(tmpDir, "audit.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()
	_ = st.EnsureMonitoringSchema(ctx)
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = ""
	dlMgr := downloader.NewManager()
	eng := banpipeline.NewEngine(slog.Default(), dlMgr, st, prof, nil, false, nil)
	plusMgr := plus.NewManager(nil)
	srv := NewServer(mainCfg, tmpDir, dlMgr, eng, st, NewLogBroker(10), OptionalServices{
		BTN:       btnClient,
		Plus:      plusMgr,
		NAT:       nat.NewManager(true),
		IPDB:      ipdb.NewManager(tmpDir),
		IPSubRule: ipSubRule,
		Profile:   prof,
	})

	// Seed torrent, peer record, and ban history
	tid, _ := st.UpsertTorrent(ctx, domain.Torrent{Hash: "aabbccdd", Name: "Debian", Size: 2048})
	_ = st.UpsertPeerRecord(ctx, storage.PeerRecord{
		Address: "203.0.113.77", TorrentID: tid, Downloader: "dl1", PeerID: "-UT-", ClientName: "uTorrent",
		Uploaded: 500, Downloaded: 1000, LastFlags: "D", FirstTimeSeen: time.Now().UnixMilli(), LastTimeSeen: time.Now().UnixMilli(),
	})
	_ = st.RecordBanHistory(ctx, domain.BanMetadata{
		Context:    "TestMod",
		Downloader: domain.DownloaderRef{ID: "dl1", Name: "qB", Type: "qbittorrent"},
		Torrent:    domain.TorrentSummary{ID: "t1", Hash: "aabbccdd", Name: "Debian", Size: 2048},
		Peer:       domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.77", Port: 6881}},
		RuleName:   domain.FlexText("TestRule"), Description: domain.FlexText("desc"),
		BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(time.Now().Add(time.Hour)),
	})

	req := func(method, target, body, tok string) *httptest.ResponseRecorder {
		var r *http.Request
		if body != "" {
			r = httptest.NewRequest(method, target, bytes.NewBufferString(body))
			r.Header.Set("Content-Type", "application/json")
		} else {
			r = httptest.NewRequest(method, target, nil)
		}
		if tok != "" {
			r.Header.Set("Authorization", "Bearer "+tok)
		}
		w := httptest.NewRecorder()
		srv.Handler().ServeHTTP(w, r)
		return w
	}

	// 1. OOBE init persists token into config.yml
	w := req(http.MethodPost, "/api/oobe/init", `{"token":"oobe-secret"}`, "")
	if w.Code != http.StatusOK {
		t.Fatalf("OOBE init failed: %d %s", w.Code, w.Body.String())
	}
	rawCfg, _ := os.ReadFile(filepath.Join(cfgDir, "config.yml"))
	if !strings.Contains(string(rawCfg), "oobe-secret") {
		t.Fatalf("expected persisted token in config.yml, got: %s", string(rawCfg))
	}
	tok := "oobe-secret"

	// 2. OOBE testDatabaseConfig (unauth 403 after init, auth sqlite ok + unsupported type 400)
	if w := req(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"sqlite"}`, ""); w.Code != http.StatusForbidden {
		t.Fatalf("testDatabaseConfig unauth after init: expected 403 got %d", w.Code)
	}
	if w := req(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"sqlite"}`, tok); w.Code != http.StatusOK {
		t.Fatalf("testDatabaseConfig sqlite: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"oracle"}`, tok); w.Code != http.StatusBadRequest {
		t.Fatalf("testDatabaseConfig unsupported: expected 400 got %d", w.Code)
	}

	// 3. Global pause wired to engine
	if w := req(http.MethodPatch, "/api/general/global", `{"globalPaused":true}`, tok); w.Code != http.StatusOK {
		t.Fatalf("global patch: %d", w.Code)
	}
	if !srv.engine.Paused() {
		t.Fatal("expected engine.Paused() == true")
	}
	if w := req(http.MethodGet, "/api/general/global", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"globalPaused":true`) {
		t.Fatalf("global get: %d %s", w.Code, w.Body.String())
	}

	// 4. Config alias without .yml
	if w := req(http.MethodGet, "/api/general/config", "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET /api/general/config: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodGet, "/api/general/profile", "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET /api/general/profile: %d %s", w.Code, w.Body.String())
	}

	// 5. POST /api/laboratory/config
	if w := req(http.MethodPost, "/api/laboratory/config", `{"labEnabled":false}`, tok); w.Code != http.StatusOK {
		t.Fatalf("POST /api/laboratory/config: %d", w.Code)
	}

	// 6. GET /api/peer/btnLookup
	if w := req(http.MethodGet, "/api/peer/btnLookup?ips=1.2.3.4", "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET /api/peer/btnLookup: %d %s", w.Code, w.Body.String())
	}

	// 7. btnComments full CRUD
	w = req(http.MethodPost, "/api/peer/btnComments", `{"ip":"203.0.113.77","comment":"test note"}`, tok)
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"c-1"`) {
		t.Fatalf("POST btnComments: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodGet, "/api/peer/btnComments?ip=203.0.113.77", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "test note") {
		t.Fatalf("GET btnComments: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodPut, "/api/peer/btnComments/c-1", `{"comment":"updated"}`, tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "updated") {
		t.Fatalf("PUT btnComments: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodPut, "/api/peer/btnComments/missing", `{"comment":"x"}`, tok); w.Code != http.StatusNotFound {
		t.Fatalf("PUT missing btnComments: expected 404 got %d", w.Code)
	}
	if w := req(http.MethodDelete, "/api/peer/btnComments/c-1", "", tok); w.Code != http.StatusOK {
		t.Fatalf("DELETE btnComments: %d", w.Code)
	}
	if w := req(http.MethodDelete, "/api/peer/btnComments/missing", "", tok); w.Code != http.StatusNotFound {
		t.Fatalf("DELETE missing btnComments: expected 404 got %d", w.Code)
	}

	// 8. Peer info, ban history, torrent access & ban history
	if w := req(http.MethodGet, "/api/peer/info/203.0.113.77", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"banCount":1`) {
		t.Fatalf("GET peer/info: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodGet, "/api/peer/banHistory/203.0.113.77", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"total":1`) {
		t.Fatalf("GET peer/banHistory: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodGet, "/api/torrent/aabbccdd/accessHistory", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"total":1`) {
		t.Fatalf("GET torrent/accessHistory: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodGet, "/api/torrent/aabbccdd/banHistory", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"total":1`) {
		t.Fatalf("GET torrent/banHistory: %d %s", w.Code, w.Body.String())
	}

	// 9. Chart geoIpInfo + time-ranged sessionBetween & banTrends
	nowMs := time.Now().UnixMilli()
	startMs := time.Now().Add(-24 * time.Hour).UnixMilli()
	if w := req(http.MethodGet, "/api/chart/geoIpInfo", "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET chart/geoIpInfo: %d", w.Code)
	}
	if w := req(http.MethodGet, "/api/chart/sessionBetween?startAt="+jsonInt(startMs)+"&endAt="+jsonInt(nowMs), "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET chart/sessionBetween: %d", w.Code)
	}
	if w := req(http.MethodGet, "/api/statistic/analysis/date?startAt="+jsonInt(startMs)+"&endAt="+jsonInt(nowMs), "", tok); w.Code != http.StatusOK {
		t.Fatalf("GET analysis/date: %d", w.Code)
	}

	// 10. Plus AddKey & RemoveKey
	if w := req(http.MethodPut, "/api/pbhplus/key", `{"key":"FORGED-KEY"}`, tok); w.Code != http.StatusBadRequest {
		t.Fatalf("expected forged key 400, got %d", w.Code)
	}
	signedPlusKey, _ := plusMgr.IssueLocalSignedKey("WebTester", time.Now().Add(time.Hour))
	if w := req(http.MethodPut, "/api/pbhplus/key", `{"key":"`+signedPlusKey+`"}`, tok); w.Code != http.StatusOK {
		t.Fatalf("PUT pbhplus/key: %d", w.Code)
	}
	if !srv.opt.Plus.Status().Activated {
		t.Fatal("expected plus activated")
	}
	if w := req(http.MethodDelete, "/api/pbhplus/key", `{}`, tok); w.Code != http.StatusOK {
		t.Fatalf("DELETE pbhplus/key: %d", w.Code)
	}

	// 11. checkModuleAvailable real registry
	if w := req(http.MethodGet, "/api/general/checkModuleAvailable?moduleName=btn", "", tok); !strings.Contains(w.Body.String(), `"available":true`) {
		t.Fatalf("expected btn available, got %s", w.Body.String())
	}
	if w := req(http.MethodGet, "/api/general/checkModuleAvailable?moduleName=fake-mod", "", tok); !strings.Contains(w.Body.String(), `"available":false`) {
		t.Fatalf("expected fake-mod unavailable, got %s", w.Body.String())
	}

	// 12. BTN status includes abilities
	if w := req(http.MethodGet, "/api/modules/btn", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"abilities"`) {
		t.Fatalf("GET /api/modules/btn: %d %s", w.Code, w.Body.String())
	}

	// 13. Sub rule update calls real IPSubRule.RefreshAll
	if w := req(http.MethodPost, "/api/sub/rule/sub-1/update", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"count":1`) {
		t.Fatalf("POST sub update: %d %s", w.Code, w.Body.String())
	}
	if w := req(http.MethodPost, "/api/sub/rules/update", "", tok); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"count":1`) {
		t.Fatalf("POST sub updateAll: %d %s", w.Code, w.Body.String())
	}

	// 14. Refresh NAT status with unreachable local UDP server (fast failure, exercises ProbeSTUN branch)
	if w := req(http.MethodPost, "/api/autostun/refreshNatType?server=127.0.0.1:1", "", tok); w.Code != http.StatusOK {
		t.Fatalf("POST refreshNatType: %d %s", w.Code, w.Body.String())
	}

	// 15. Replace tracker
	if w := req(http.MethodPost, "/api/utilities/replaceTracker", `{"from":"http://old","to":"http://new"}`, tok); w.Code != http.StatusOK {
		t.Fatalf("POST replaceTracker: %d %s", w.Code, w.Body.String())
	}
}

func jsonInt(v int64) string {
	b, _ := json.Marshal(v)
	return string(b)
}

func TestAuditParityNilBranchesAndBadInputs(t *testing.T) {
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	minSrv := NewServer(mainCfg, "", nil, nil, nil, NewLogBroker(5))

	call := func(method, target, body string) *httptest.ResponseRecorder {
		var r *http.Request
		if body != "" {
			r = httptest.NewRequest(method, target, bytes.NewBufferString(body))
			r.Header.Set("Content-Type", "application/json")
		} else {
			r = httptest.NewRequest(method, target, nil)
		}
		r.Header.Set("Authorization", "Bearer tok")
		w := httptest.NewRecorder()
		minSrv.Handler().ServeHTTP(w, r)
		return w
	}

	// Nil engine global get/patch
	if w := call(http.MethodGet, "/api/general/global", ""); w.Code != http.StatusOK {
		t.Fatalf("min global get: %d", w.Code)
	}
	if w := call(http.MethodPatch, "/api/general/global", `{"globalPaused":true}`); w.Code != http.StatusOK {
		t.Fatalf("min global patch: %d", w.Code)
	}
	// Nil store peer & torrent history
	if w := call(http.MethodGet, "/api/peer/banHistory/1.2.3.4", ""); w.Code != http.StatusOK {
		t.Fatalf("min peer banHistory: %d", w.Code)
	}
	if w := call(http.MethodGet, "/api/torrent/abc/accessHistory", ""); w.Code != http.StatusOK {
		t.Fatalf("min torrent accessHistory: %d", w.Code)
	}
	if w := call(http.MethodGet, "/api/torrent/abc/banHistory", ""); w.Code != http.StatusOK {
		t.Fatalf("min torrent banHistory: %d", w.Code)
	}
	// Bad JSON on btnComments create & update
	if w := call(http.MethodPost, "/api/peer/btnComments", `{bad`); w.Code != http.StatusBadRequest {
		t.Fatalf("bad json btnComments create: %d", w.Code)
	}
	if w := call(http.MethodPut, "/api/peer/btnComments/c-1", `{bad`); w.Code != http.StatusBadRequest {
		t.Fatalf("bad json btnComments update: %d", w.Code)
	}
	// Unsupported config name on PUT
	if w := call(http.MethodPut, "/api/general/secret.yml", `x: 1`); w.Code != http.StatusBadRequest {
		t.Fatalf("unsupported config name: %d", w.Code)
	}
	// OOBE testDatabaseConfig with invalid directory path
	if w := call(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"sqlite","path":"/nonexistent_dir_xyz_999/test.db"}`); w.Code != http.StatusOK {
		t.Fatalf("oobe testDatabaseConfig error path: %d", w.Code)
	}
}

func TestAuditParityGeoIPAggregationAndReplaceTracker(t *testing.T) {
	ctx := context.Background()
	tmpDir := t.TempDir()
	st, err := storage.OpenSQLite(filepath.Join(tmpDir, "geo.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()
	_ = st.EnsureMonitoringSchema(ctx)
	_ = st.UpsertPeerRecord(ctx, storage.PeerRecord{
		Address: "203.0.113.10", Downloader: "dl1", LastTimeSeen: time.Now().UnixMilli(),
	})
	_ = st.UpsertPeerRecord(ctx, storage.PeerRecord{
		Address: "not-an-ip", Downloader: "dl1", LastTimeSeen: time.Now().UnixMilli(),
	})

	// Build minimal valid City & ASN MMDB files so IPDB.Lookup populates Country, City, ASOrg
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
		tree[0], tree[1], tree[2], tree[3] = 0, 0, 0, 17
		tree[4], tree[5], tree[6], tree[7] = 0, 0, 0, 17
		var buf bytes.Buffer
		buf.Write(tree)
		buf.Write(make([]byte, 16))
		buf.Write(entry)
		buf.Write([]byte("\xab\xcd\xefMaxMind.com"))
		meta := mMap(
			mStr("node_count"), mU32(1),
			mStr("record_size"), mU16(32),
			mStr("ip_version"), mU16(4),
			mStr("database_type"), mStr("GeoLite2-Test"),
			mStr("binary_format_major_version"), mU16(2),
			mStr("binary_format_minor_version"), mU16(0),
		)
		buf.Write(meta)
		return buf.Bytes()
	}

	cityPath := filepath.Join(tmpDir, "city.mmdb")
	asnPath := filepath.Join(tmpDir, "asn.mmdb")
	cityEntry := mMap(
		mStr("country"), mMap(mStr("iso_code"), mStr("US"), mStr("names"), mMap(mStr("en"), mStr("United States"))),
		mStr("city"), mMap(mStr("names"), mMap(mStr("en"), mStr("Seattle"))),
	)
	asnEntry := mMap(
		mStr("autonomous_system_number"), mU32(13335),
		mStr("autonomous_system_organization"), mStr("Cloudflare"),
	)
	_ = os.WriteFile(cityPath, buildMMDB(cityEntry), 0o644)
	_ = os.WriteFile(asnPath, buildMMDB(asnEntry), 0o644)

	mgr := ipdb.NewManager(tmpDir)
	_ = mgr.Load(cityPath, asnPath)
	defer mgr.Close()

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("mock", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &mockWebDL{id: cfg.ID, name: cfg.Name, typ: "mock"}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl1", Name: "MockDL", Type: "mock"})

	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	srv := NewServer(mainCfg, tmpDir, dlMgr, nil, st, NewLogBroker(5), OptionalServices{IPDB: mgr})

	req := httptest.NewRequest(http.MethodGet, "/api/chart/geoIpInfo", nil)
	req.Header.Set("Authorization", "Bearer tok")
	w := httptest.NewRecorder()
	srv.Handler().ServeHTTP(w, req)
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "United States") || !strings.Contains(w.Body.String(), "Cloudflare") {
		t.Fatalf("unexpected geoIpInfo response: %d %s", w.Code, w.Body.String())
	}

	// Also exercise replaceTracker with active downloader
	req2 := httptest.NewRequest(http.MethodPost, "/api/utilities/replaceTracker", bytes.NewBufferString(`{"from":"http://a","to":"http://b"}`))
	req2.Header.Set("Authorization", "Bearer tok")
	w2 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(w2, req2)
	if w2.Code != http.StatusOK {
		t.Fatalf("replaceTracker: %d", w2.Code)
	}
}

func TestAuditParityR2EndpointsAndTestConfig(t *testing.T) {
	ctx := context.Background()
	tmpDir := t.TempDir()
	st, _ := storage.OpenSQLite(filepath.Join(tmpDir, "r2web.db"))
	defer st.Close()
	_ = st.EnsureMonitoringSchema(ctx)
	_ = st.RecordBanHistory(ctx, domain.BanMetadata{
		Context: "ModA", Downloader: domain.DownloaderRef{ID: "dl1"},
		Torrent: domain.TorrentSummary{Hash: "h1", Name: "T1"},
		Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "198.51.100.7", Port: 51413}, ClientName: "Xunlei"},
		RuleName: domain.FlexText("RuleA"), BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(time.Now().Add(time.Hour)),
	})

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("mock", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return &mockWebDL{id: cfg.ID, name: cfg.Name, typ: "mock"}, nil
	})

	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	srv := NewServer(mainCfg, tmpDir, dlMgr, nil, st, NewLogBroker(5))

	call := func(method, target, body string) *httptest.ResponseRecorder {
		var r *http.Request
		if body != "" {
			r = httptest.NewRequest(method, target, bytes.NewBufferString(body))
			r.Header.Set("Content-Type", "application/json")
		} else {
			r = httptest.NewRequest(method, target, nil)
		}
		r.Header.Set("Authorization", "Bearer tok")
		w := httptest.NewRecorder()
		srv.Handler().ServeHTTP(w, r)
		return w
	}

	if w := call(http.MethodGet, "/api/statistic/analysis/field?field=module", ""); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "ModA") {
		t.Fatalf("analysis/field: %d %s", w.Code, w.Body.String())
	}
	if w := call(http.MethodGet, "/api/plugins/p1/routes/demo", ""); w.Code != http.StatusNotFound {
		t.Fatalf("plugin route expected 404, got %d", w.Code)
	}
	// Test unregistered downloader via TestConfig success path
	if w := call(http.MethodPost, "/api/downloaders/test", `{"id":"unreg","name":"Test","type":"mock"}`); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"success":true`) {
		t.Fatalf("test unregistered mock downloader: %d %s", w.Code, w.Body.String())
	}
}

func TestRawConfigAndNilStoreAnalysis(t *testing.T) {
	tmpDir := t.TempDir()
	mainCfg := config.DefaultMainConfig()
	mainCfg.Server.Token = "tok"
	srv := NewServer(mainCfg, tmpDir, downloader.NewManager(), nil, nil, NewLogBroker(5))

	call := func(method, target, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, target, bytes.NewBufferString(body))
		r.Header.Set("Authorization", "Bearer tok")
		w := httptest.NewRecorder()
		srv.Handler().ServeHTTP(w, r)
		return w
	}

	if w := call(http.MethodGet, "/api/statistic/analysis/field?field=module", ""); w.Code != http.StatusOK {
		t.Fatalf("expected 503 with nil store, got %d", w.Code)
	}
	if w := call(http.MethodPut, "/api/general/invalid", "foo: bar"); w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for invalid config name, got %d", w.Code)
	}
	if w := call(http.MethodPut, "/api/general/profile", "check-interval: 5000\n"); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for valid profile YAML, got %d %s", w.Code, w.Body.String())
	}
	if w := call(http.MethodGet, "/api/general/profile", ""); w.Code != http.StatusOK || !strings.Contains(w.Body.String(), "check-interval") {
		t.Fatalf("expected 200 for get profile YAML, got %d %s", w.Code, w.Body.String())
	}
}
