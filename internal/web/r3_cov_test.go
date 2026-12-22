package web

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

func TestRound3WebSecurityAndPersistence(t *testing.T) {
	// 1. formatPrefix & prefixBounds helpers (IPv4 single, IPv4 CIDR, IPv6 single, IPv6 CIDR)
	if got := formatPrefix(netip.MustParsePrefix("1.2.3.4/32")); got != "1.2.3.4" {
		t.Fatalf("formatPrefix single: %s", got)
	}
	if got := formatPrefix(netip.MustParsePrefix("1.2.3.0/24")); got != "1.2.3.0/24" {
		t.Fatalf("formatPrefix cidr: %s", got)
	}
	s4, e4 := prefixBounds(netip.MustParsePrefix("192.0.2.0/24"))
	if s4 != "192.0.2.0" || e4 != "192.0.2.255" {
		t.Fatalf("prefixBounds v4: %s-%s", s4, e4)
	}
	s6, e6 := prefixBounds(netip.MustParsePrefix("2001:db8::/120"))
	if s6 != "2001:db8::" || e6 != "2001:db8::ff" {
		t.Fatalf("prefixBounds v6: %s-%s", s6, e6)
	}
	if constantTimeTokenEq("a", "ab") || constantTimeTokenEq("", "") || !constantTimeTokenEq("tok", "tok") {
		t.Fatal("constantTimeTokenEq mismatch")
	}

	dir := t.TempDir()
	mainCfg, err := config.LoadOrCreateMain(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateMain: %v", err)
	}
	mainCfg.Server.Token = "r3-token"
	profCfg, err := config.LoadOrCreateProfile(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateProfile: %v", err)
	}
	store, err := storage.OpenSQLite(filepath.Join(dir, "r3.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer store.Close()

	dlMgr := downloader.NewManager()
	eng := banpipeline.NewEngine(nil, dlMgr, store, profCfg, nil, false, nil)
	_ = eng.ManualBan(context.Background(), "203.0.113.0/24", "cidr-test", 0)

	reloaded := false
	ipSub := rule.NewIPBlackRuleList(profCfg.Module.IPBlackRuleList, profCfg.GlobalBanDuration())
	srv := NewServer(mainCfg, dir, dlMgr, eng, store, NewLogBroker(32), OptionalServices{
		Profile:   profCfg,
		IPSubRule: ipSub,
		OnReload: func() error {
			reloaded = true
			return nil
		},
	})
	h := srv.Handler()

	call := func(method, path, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, bytes.NewBufferString(body))
		req.Header.Set("Authorization", "Bearer "+mainCfg.Server.Token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		return w
	}

	// 2. OOBE testDatabaseConfig: reject traversal & unsupported DB, accept sqlite
	if w := call(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"sqlite","path":"../escape.db"}`); w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on path traversal, got %d", w.Code)
	}
	if w := call(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"oracle"}`); w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on unsupported db, got %d", w.Code)
	}
	if w := call(http.MethodPost, "/api/oobe/testDatabaseConfig", `{"type":"sqlite"}`); w.Code != http.StatusOK {
		t.Fatalf("expected 200 on sqlite test, got %d", w.Code)
	}

	// 3. Raw config YAML validation + reload + token update
	if w := call(http.MethodPut, "/api/general/config.yml", ":\n  - [invalid yaml"); w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on invalid YAML, got %d", w.Code)
	}
	if w := call(http.MethodPut, "/api/general/config.yml", "server:\n  token: r3-token\n"); w.Code != http.StatusOK || !reloaded {
		t.Fatalf("expected 200 and OnReload invoked, got code=%d reloaded=%v", w.Code, reloaded)
	}

	// 4. Rule sub upsert persists profile.yml
	srv.persistProfileConfig()
	if w := call(http.MethodPut, "/api/sub/rule", `{"ruleId":"r3-sub","ruleName":"R3","subUrl":"http://127.0.0.1/list.txt","enabled":true}`); w.Code != http.StatusOK {
		t.Fatalf("PUT /api/sub/rule: %d %s", w.Code, w.Body.String())
	}

	// 5. Blocklist plain & dat-emule expand CIDR bounds + GET /api/bans preserves CIDR mask
	if w := call(http.MethodGet, "/blocklist/p2p-plain-format", ""); !strings.Contains(w.Body.String(), "203.0.113.0-203.0.113.255") {
		t.Fatalf("expected CIDR range in p2p-plain-format, got %s", w.Body.String())
	}
	if w := call(http.MethodGet, "/blocklist/dat-emule", ""); !strings.Contains(w.Body.String(), "203.000.113.000 - 203.000.113.255") {
		t.Fatalf("expected CIDR range in dat-emule, got %s", w.Body.String())
	}
	if w := call(http.MethodGet, "/api/bans", ""); !strings.Contains(w.Body.String(), "203.0.113.0/24") {
		t.Fatalf("expected CIDR mask in GET /api/bans, got %s", w.Body.String())
	}

	// 6. Heapdump returns binary pprof profile
	if w := call(http.MethodGet, "/api/general/heapdump", ""); w.Code != http.StatusOK || w.Body.Len() == 0 {
		t.Fatalf("expected non-empty heapdump pprof, got code=%d len=%d", w.Code, w.Body.Len())
	}
}

type r3NonFlusherWriter struct {
	hdr  http.Header
	code int
	buf  bytes.Buffer
}

func (n *r3NonFlusherWriter) Header() http.Header         { return n.hdr }
func (n *r3NonFlusherWriter) Write(b []byte) (int, error) { return n.buf.Write(b) }
func (n *r3NonFlusherWriter) WriteHeader(c int)           { n.code = c }

func TestRound3WebErrorBranches(t *testing.T) {
	dir := t.TempDir()
	mainCfg, _ := config.LoadOrCreateMain(dir)
	mainCfg.Server.Token = "err-tok"
	profCfg, _ := config.LoadOrCreateProfile(dir)
	st, _ := storage.OpenSQLite(filepath.Join(dir, "closed.db"))
	_ = st.Close() // closed DB to test 500 error branches cleanly

	dlMgr := downloader.NewManager()
	eng := banpipeline.NewEngine(nil, dlMgr, st, profCfg, nil, false, nil)
	srv := NewServer(mainCfg, dir, dlMgr, eng, st, NewLogBroker(8), OptionalServices{Profile: profCfg})
	h := srv.Handler()

	// Closed-DB 500 paths
	for _, path := range []string{
		"/api/peer/banHistory/1.2.3.4",
		"/api/torrent/abc/accessHistory",
		"/api/torrent/abc/banHistory",
		"/api/statistic/analysis/field?field=rule",
	} {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer err-tok")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != http.StatusInternalServerError {
			t.Fatalf("expected 500 on closed DB for %s, got %d", path, w.Code)
		}
	}

	// Non-flusher SSE path
	nf := &r3NonFlusherWriter{hdr: http.Header{}}
	req := httptest.NewRequest(http.MethodGet, "/api/general/tasks/live", nil)
	req.Header.Set("Authorization", "Bearer err-tok")
	srv.handleTasksLive(nf, req)
	if nf.code != http.StatusInternalServerError {
		t.Fatalf("expected 500 for non-flusher, got %d", nf.code)
	}

	// persistMainConfig / persistProfileConfig with empty cfgDir
	srvEmpty := NewServer(mainCfg, "", dlMgr, eng, nil, NewLogBroker(8), OptionalServices{})
	srvEmpty.persistMainConfig()
	srvEmpty.persistProfileConfig()
}

type errReader struct{}

func (errReader) Read([]byte) (int, error) { return 0, http.ErrBodyReadAfterClose }

func TestRound3PutRawConfigErrors(t *testing.T) {
	dir := t.TempDir()
	mainCfg, _ := config.LoadOrCreateMain(dir)
	mainCfg.Server.Token = "err-tok"
	profCfg, _ := config.LoadOrCreateProfile(dir)
	dlMgr := downloader.NewManager()
	eng := banpipeline.NewEngine(nil, dlMgr, nil, profCfg, nil, false, nil)
	srv := NewServer(mainCfg, dir, dlMgr, eng, nil, NewLogBroker(8), OptionalServices{Profile: profCfg})

	// 1. Body read error
	req := httptest.NewRequest(http.MethodPut, "/api/general/config.yml", errReader{})
	req.SetPathValue("configName", "config.yml")
	w := httptest.NewRecorder()
	srv.handlePutRawConfig(w, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 on body read error, got %d", w.Code)
	}

	// 2. WriteFile failure when config.yml is a directory
	badDir := t.TempDir()
	srvBad := NewServer(mainCfg, badDir, dlMgr, eng, nil, NewLogBroker(8), OptionalServices{Profile: profCfg})
	req2 := httptest.NewRequest(http.MethodPut, "/api/general/config.yml", strings.NewReader("server:\n  http: 9898\n"))
	req2.SetPathValue("configName", "config.yml")
	_ = os.MkdirAll(filepath.Join(badDir, "config", "config.yml"), 0o755)
	w2 := httptest.NewRecorder()
	srvBad.handlePutRawConfig(w2, req2)
	if w2.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 when config.yml is a directory, got %d", w2.Code)
	}

	// 3. Nil engine on handleBlocklistEmule
	srvNilEng := NewServer(mainCfg, "", dlMgr, nil, nil, NewLogBroker(8), OptionalServices{})
	w3 := httptest.NewRecorder()
	srvNilEng.handleBlocklistEmule(w3, httptest.NewRequest(http.MethodGet, "/blocklist/dat-emule", nil))
	if w3.Code != http.StatusOK {
		t.Fatalf("expected 200 on nil engine emule, got %d", w3.Code)
	}
}
