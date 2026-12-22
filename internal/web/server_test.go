package web

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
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
	"github.com/PBH-BTN/peerbanhelper-go/internal/nat"
	"github.com/PBH-BTN/peerbanhelper-go/internal/plus"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

type mockWebDL struct {
	id, name, typ string
	paused        bool
	loginErr      error
}

func (m *mockWebDL) ID() string                                                      { return m.id }
func (m *mockWebDL) Name() string                                                    { return m.name }
func (m *mockWebDL) Type() string                                                    { return m.typ }
func (m *mockWebDL) Paused() bool                                                    { return m.paused }
func (m *mockWebDL) IgnorePrivate() bool                                             { return false }
func (m *mockWebDL) Features() domain.FeatureFlag                                    { return 0 }
func (m *mockWebDL) Login(context.Context) error                                     { return m.loginErr }
func (m *mockWebDL) ListTorrents(context.Context) ([]domain.Torrent, error)          { return nil, nil }
func (m *mockWebDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) { return nil, nil }
func (m *mockWebDL) SetBanList(context.Context, []netip.Prefix, []domain.BanMetadata, []domain.BanMetadata) error {
	return nil
}
func (m *mockWebDL) Stats(context.Context) (domain.DownloaderStats, error) {
	return domain.DownloaderStats{}, nil
}
func (m *mockWebDL) Close() error { return nil }

func doReq(t *testing.T, h http.Handler, method, path, token string, body any) *httptest.ResponseRecorder {
	t.Helper()
	var r io.Reader
	if body != nil {
		if raw, ok := body.(string); ok {
			r = strings.NewReader(raw)
		} else {
			b, _ := json.Marshal(body)
			r = bytes.NewReader(b)
		}
	}
	req := httptest.NewRequest(method, path, r)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	rr := httptest.NewRecorder()
	h.ServeHTTP(rr, req)
	return rr
}

func TestWebServerAllEndpointsAndStatic(t *testing.T) {
	ctx := context.Background()
	dataDir := t.TempDir()
	cfg := config.DefaultMainConfig()
	cfg.Server.Token = "" // start uninitialized to test OOBE
	cfg.Server.AllowCORS = true

	store, err := storage.OpenSQLite(filepath.Join(dataDir, "persist", "peerbanhelper-nt.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	_ = store.EnsureMonitoringSchema(ctx)
	_, _ = store.CreateAlert(ctx, "WARN", "a1", "TestAlert", "Body")
	_ = store.RecordTrafficSample(ctx, "dl1", time.Now(), 100, 200)

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("mock", func(c config.DownloaderSettings) (downloader.Downloader, error) {
		var lerr error
		if c.ID == "dl-fail" {
			lerr = errors.New("login denied")
		}
		return &mockWebDL{id: c.ID, name: c.Name, typ: c.Type, paused: c.Paused, loginErr: lerr}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl1", Name: "qB", Type: "mock", Endpoint: "http://127.0.0.1:8080"})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl-fail", Name: "qBFail", Type: "mock", Endpoint: "http://127.0.0.1:8082"})

	prof := config.DefaultProfileConfig()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	eng := banpipeline.NewEngine(logger, dlMgr, store, prof, nil, true, nil)

	// LogBroker capacity <= 0 default + ring overflow
	defaultBroker := NewLogBroker(0)
	defaultBroker.Publish("INFO", "ok")
	broker := NewLogBroker(2)
	broker.Publish("INFO", "m1")
	broker.Publish("INFO", "m2")
	broker.Publish("INFO", "m3")
	if len(broker.History()) != 2 {
		t.Fatalf("expected ring buffer cap 2, got %d", len(broker.History()))
	}

	// External WebUI dir for static SPA fallback test
	uiDir := t.TempDir()
	_ = os.WriteFile(filepath.Join(uiDir, "index.html"), []byte("<html>SPA</html>"), 0o644)
	_ = os.WriteFile(filepath.Join(uiDir, "app.js"), []byte("console.log(1)"), 0o644)

	pushSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer pushSrv.Close()

	srv := NewServer(cfg, dataDir, dlMgr, eng, store, broker, OptionalServices{
		BTN:      btn.NewClient(btn.Config{Enabled: false}),
		Push:     push.NewDispatcher([]push.ChannelConfig{{Name: "w", Type: "webhook", Enabled: true, URL: pushSrv.URL}}),
		NAT:      nat.NewManager(true),
		Plus:     plus.NewManager(nil),
		WebUIDir: uiDir,
	})
	h := srv.Handler()

	// 0. CORS OPTIONS preflight & uninitialized 403
	if rr := doReq(t, h, http.MethodOptions, "/api/bans", "", nil); rr.Code != http.StatusNoContent {
		t.Fatalf("CORS OPTIONS expected 204, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodGet, "/api/bans", "", nil); rr.Code != http.StatusForbidden {
		t.Fatalf("uninitialized expected 403, got %d", rr.Code)
	}

	// 1. OOBE Init
	if rr := doReq(t, h, http.MethodPost, "/api/oobe/init", "", map[string]any{"token": ""}); rr.Code != http.StatusBadRequest {
		t.Fatalf("empty OOBE token expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/oobe/init", "", map[string]any{"token": "secret123"}); rr.Code != http.StatusOK {
		t.Fatalf("OOBE init expected 200, got %d: %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodPost, "/api/oobe/init", "", map[string]any{"token": "other"}); rr.Code != http.StatusForbidden {
		t.Fatalf("repeat OOBE expected 403, got %d", rr.Code)
	}

	// 2. Auth: unauth -> 403, bad JSON login -> 400, login bad -> 401, login good -> 200 + cookie, ?token= query auth, logout -> 200
	if rr := doReq(t, h, http.MethodGet, "/api/bans", "", nil); rr.Code != http.StatusForbidden {
		t.Fatalf("unauth expected 403, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/auth/login", "", "{bad-json"); rr.Code != http.StatusBadRequest {
		t.Fatalf("bad login JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/auth/login", "", map[string]any{"token": "wrong"}); rr.Code != http.StatusUnauthorized {
		t.Fatalf("bad login expected 401, got %d", rr.Code)
	}
	loginRR := doReq(t, h, http.MethodPost, "/api/auth/login", "", map[string]any{"token": "secret123"})
	if loginRR.Code != http.StatusOK || len(loginRR.Result().Cookies()) == 0 {
		t.Fatalf("good login failed: %d", loginRR.Code)
	}
	// Cookie auth
	cookieReq := httptest.NewRequest(http.MethodGet, "/api/general/status", nil)
	cookieReq.AddCookie(loginRR.Result().Cookies()[0])
	cookieRR := httptest.NewRecorder()
	h.ServeHTTP(cookieRR, cookieReq)
	if cookieRR.Code != http.StatusOK {
		t.Fatalf("cookie auth failed: %d", cookieRR.Code)
	}
	// Query ?token= auth
	if rr := doReq(t, h, http.MethodGet, "/api/general/status?token=secret123", "", nil); rr.Code != http.StatusOK {
		t.Fatalf("query token auth failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/auth/logout", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("logout failed: %d", rr.Code)
	}

	// 3. Manifest & Status
	if rr := doReq(t, h, http.MethodGet, "/api/metadata/manifest", "", nil); rr.Code != http.StatusOK {
		t.Fatalf("manifest failed: %d", rr.Code)
	}

	// 4. Downloaders CRUD + Test + Error branches
	if rr := doReq(t, h, http.MethodGet, "/api/downloaders", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("list downloaders failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPut, "/api/downloaders", "secret123", "{bad"); rr.Code != http.StatusBadRequest {
		t.Fatalf("put bad JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPut, "/api/downloaders", "secret123", map[string]any{"id": "x", "type": "unknown"}); rr.Code != http.StatusBadRequest {
		t.Fatalf("put unknown type expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPut, "/api/downloaders", "secret123", map[string]any{"id": "dl2", "name": "qB2", "type": "mock", "endpoint": "http://127.0.0.1:8081"}); rr.Code != http.StatusOK {
		t.Fatalf("put downloader failed: %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodPost, "/api/downloaders/test", "secret123", "{bad"); rr.Code != http.StatusBadRequest {
		t.Fatalf("test bad JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/downloaders/test", "secret123", map[string]any{"id": "unregistered", "type": "unknown"}); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), `"success":false`) {
		t.Fatalf("test unregistered expected 200 success=false, got %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodPost, "/api/downloaders/test", "secret123", map[string]any{"id": "dl-fail"}); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), "login denied") {
		t.Fatalf("test login fail unexpected: %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodPost, "/api/downloaders/test", "secret123", map[string]any{"id": "dl2"}); rr.Code != http.StatusOK {
		t.Fatalf("test downloader failed: %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodDelete, "/api/downloaders/dl2", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("delete downloader failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodDelete, "/api/downloaders/missing", "secret123", nil); rr.Code != http.StatusNotFound {
		t.Fatalf("delete missing expected 404, got %d", rr.Code)
	}

	// 5. Bans, Manual Ban/Unban, Logs, Ranks, Blocklist + Error branches
	if rr := doReq(t, h, http.MethodPut, "/api/bans", "secret123", "{bad"); rr.Code != http.StatusBadRequest {
		t.Fatalf("manual ban bad JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPut, "/api/bans", "secret123", map[string]any{"addresses": []string{"not-an-ip"}}); rr.Code != http.StatusBadRequest {
		t.Fatalf("manual ban bad IP expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPut, "/api/bans", "secret123", map[string]any{"addresses": []string{"203.0.113.5", "198.51.100.0/24"}, "reason": "test", "duration": 60000}); rr.Code != http.StatusOK {
		t.Fatalf("manual ban failed: %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodGet, "/api/bans?page=99&pageSize=10", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("list bans out-of-range page failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodGet, "/api/bans?limit=10", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("list bans failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodGet, "/blocklist/p2p-plain-format", "", nil); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), "::ffff:cb00:7105") {
		t.Fatalf("blocklist failed: %d %s", rr.Code, rr.Body.String())
	}
	// Default page/pageSize on logs & ranks
	if rr := doReq(t, h, http.MethodGet, "/api/bans/logs", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("ban logs default failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodGet, "/api/bans/ranks", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("ban ranks default failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodDelete, "/api/bans", "secret123", "{bad"); rr.Code != http.StatusBadRequest {
		t.Fatalf("unban bad JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodDelete, "/api/bans", "secret123", []string{"203.0.113.5"}); rr.Code != http.StatusOK {
		t.Fatalf("manual unban failed: %d %s", rr.Code, rr.Body.String())
	}

	// 6. Alerts, Charts, Counter, Optional services, Push test
	if rr := doReq(t, h, http.MethodGet, "/api/alerts", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("alerts failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPatch, "/api/alert/notanumber/dismiss", "secret123", nil); rr.Code != http.StatusBadRequest {
		t.Fatalf("invalid alert ID expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPatch, "/api/alert/1/dismiss", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("dismiss alert failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/alert/dismissAll", "secret123", nil); rr.Code != http.StatusOK {
		t.Fatalf("dismissAll failed: %d", rr.Code)
	}
	for _, ep := range []string{"/api/statistic/counter", "/api/statistic/analysis/banTrends", "/api/chart/traffic", "/api/modules/btn", "/api/plus/status", "/api/autostun/status", "/api/logs/history"} {
		if rr := doReq(t, h, http.MethodGet, ep, "secret123", nil); rr.Code != http.StatusOK {
			t.Fatalf("GET %s failed: %d", ep, rr.Code)
		}
	}
	if rr := doReq(t, h, http.MethodPost, "/api/push/test", "secret123", "{bad"); rr.Code != http.StatusBadRequest {
		t.Fatalf("push test bad JSON expected 400, got %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodPost, "/api/push/test", "secret123", push.ChannelConfig{Name: "w", Type: "webhook", Enabled: true, URL: pushSrv.URL}); rr.Code != http.StatusOK {
		t.Fatalf("push test webhook failed: %d %s", rr.Code, rr.Body.String())
	}
	if rr := doReq(t, h, http.MethodPost, "/api/push/test", "secret123", push.ChannelConfig{Name: "u", Type: "unknown", Enabled: true}); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), "false") {
		t.Fatalf("push test error branch unexpected: %d %s", rr.Code, rr.Body.String())
	}

	// 7. Nil OptionalServices branches
	nilSrv := NewServer(cfg, dataDir, dlMgr, eng, store, broker, OptionalServices{})
	nh := nilSrv.Handler()
	for _, ep := range []string{"/api/modules/btn", "/api/plus/status", "/api/autostun/status"} {
		if rr := doReq(t, nh, http.MethodGet, ep, "secret123", nil); rr.Code != http.StatusOK {
			t.Fatalf("nil-opt GET %s failed: %d", ep, rr.Code)
		}
	}
	if rr := doReq(t, nh, http.MethodPost, "/api/push/test", "secret123", push.ChannelConfig{Name: "w", Type: "webhook", Enabled: true, URL: pushSrv.URL}); rr.Code != http.StatusOK {
		t.Fatalf("nil-opt push test failed: %d", rr.Code)
	}

	// 8. SSE live logs stream
	sseCtx, sseCancel := context.WithCancel(context.Background())
	sseReq := httptest.NewRequest(http.MethodGet, "/api/logs/live", nil).WithContext(sseCtx)
	sseReq.Header.Set("Authorization", "Bearer secret123")
	sseRR := httptest.NewRecorder()
	done := make(chan struct{})
	go func() {
		h.ServeHTTP(sseRR, sseReq)
		close(done)
	}()
	time.Sleep(20 * time.Millisecond)
	broker.Publish("WARN", "live event")
	time.Sleep(20 * time.Millisecond)
	sseCancel()
	<-done
	if !strings.Contains(sseRR.Body.String(), "live event") {
		t.Fatalf("SSE stream missing event: %q", sseRR.Body.String())
	}

	// 9. Static SPA serving (external dir, missing dir fallback, embedded fallback + unknown path)
	if rr := doReq(t, h, http.MethodGet, "/app.js", "", nil); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), "console.log") {
		t.Fatalf("static asset failed: %d", rr.Code)
	}
	if rr := doReq(t, h, http.MethodGet, "/dashboard/bans", "", nil); rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), "SPA") {
		t.Fatalf("SPA fallback failed: %d", rr.Code)
	}
	embHandler := spaHandler("/non-existent-webui-dir")
	for _, p := range []string{"/", "/some/spa/route"} {
		embRR := httptest.NewRecorder()
		embHandler.ServeHTTP(embRR, httptest.NewRequest(http.MethodGet, p, nil))
		if embRR.Code != http.StatusOK {
			t.Fatalf("embedded SPA %s failed: %d", p, embRR.Code)
		}
	}

	// 10. Closed store triggers 500 error branches across DB-backed handlers
	_ = store.Close()
	for _, tc := range []struct{ method, path string }{
		{http.MethodGet, "/api/bans/logs"},
		{http.MethodGet, "/api/bans/ranks"},
		{http.MethodGet, "/api/alerts"},
		{http.MethodPatch, "/api/alert/1/dismiss"},
		{http.MethodPost, "/api/alert/dismissAll"},
		{http.MethodGet, "/api/statistic/analysis/banTrends"},
		{http.MethodGet, "/api/chart/traffic"},
	} {
		if rr := doReq(t, h, tc.method, tc.path, "secret123", nil); rr.Code != http.StatusInternalServerError {
			t.Fatalf("closed store %s %s expected 500, got %d", tc.method, tc.path, rr.Code)
		}
	}
}
