package main

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestRunLifecycleAndBuildRules(t *testing.T) {
	// Local mock server for IP subscription, BTN, and Transmission RPC
	mockSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/rules.txt":
			_, _ = w.Write([]byte("198.51.100.0/24\n"))
		case "/btn/config":
			_ = json.NewEncoder(w).Encode(map[string]any{"ability": map[string]any{}})
		case "/transmission/rpc":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"torrents": []map[string]any{
						{
							"id": 1, "hashString": "h1", "name": "iso", "totalSize": 1000, "percentDone": 1.0,
							"peers": []map[string]any{
								{"address": "203.0.113.10", "port": 51413, "clientName": "Xunlei 0.0.1.9", "progress": 0.1},
							},
						},
					},
				},
			})
		default:
			w.WriteHeader(http.StatusOK)
		}
	}))
	defer mockSrv.Close()

	dir := t.TempDir()
	cfg := config.DefaultMainConfig()
	cfg.Server.HTTP = 0 // ephemeral OS port
	cfg.Server.Address = "127.0.0.1"
	cfg.Server.Token = "test-tok"
	cfg.BTN.Enabled = true
	cfg.BTN.ConfigURL = mockSrv.URL + "/btn/config"
	cfg.Clients = map[string]config.DownloaderSettings{
		"tr1": {ID: "tr1", Name: "TR", Type: "transmission", Endpoint: mockSrv.URL + "/transmission/rpc"},
	}
	if err := config.SaveYAML(filepath.Join(dir, "config", "config.yml"), cfg); err != nil {
		t.Fatal(err)
	}

	prof := config.DefaultProfileConfig()
	prof.CheckIntervalMillis = 30
	prof.Module.IPBlackRuleList.Enabled = true
	prof.Module.IPBlackRuleList.CheckInterval = 40
	prof.Module.IPBlackRuleList.Rules = config.IPRuleSubscriptionList{
		{ID: "sub1", Enabled: true, Name: "TestSub", URL: mockSrv.URL + "/rules.txt"},
	}
	prof.Module.AutoRangeBan.Enabled = true
	if err := config.SaveYAML(filepath.Join(dir, "config", "profile.yml"), prof); err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 180*time.Millisecond)
	defer cancel()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	if err := run(ctx, dir, "", logger); err != nil {
		t.Fatalf("run() returned error: %v", err)
	}

	// Test IPBlackRuleList CheckInterval <= 0 fallback
	dir2 := t.TempDir()
	cfg2 := config.DefaultMainConfig()
	cfg2.Server.HTTP = 0
	cfg2.Server.Address = "127.0.0.1"
	cfg2.Server.Token = "tok"
	cfg2.BTN.Enabled = true
	cfg2.BTN.ConfigURL = "http://127.0.0.1:1/bad" // trigger BTN warn path
	_ = config.SaveYAML(filepath.Join(dir2, "config", "config.yml"), cfg2)
	prof2 := config.DefaultProfileConfig()
	prof2.CheckIntervalMillis = 50
	prof2.Module.IPBlackRuleList.Enabled = true
	prof2.Module.IPBlackRuleList.CheckInterval = 0
	prof2.Module.IPBlackRuleList.Rules = config.IPRuleSubscriptionList{{ID: "s1", Enabled: true, URL: mockSrv.URL + "/rules.txt"}}
	_ = config.SaveYAML(filepath.Join(dir2, "config", "profile.yml"), prof2)

	ctx2, cancel2 := context.WithTimeout(context.Background(), 600*time.Millisecond)
	defer cancel2()
	if err := run(ctx2, dir2, "", logger); err != nil {
		t.Fatalf("run() fallback interval error: %v", err)
	}

	// buildRules error paths
	badProf := config.DefaultProfileConfig()
	badProf.Module.PeerIDBlacklist.BannedPeerID = []string{`{"method":"REGEX","content":"["}`}
	if _, _, _, err := buildRules("", badProf, nil, btn.NewClient(btn.Config{}), nil, nil); err == nil {
		t.Fatal("expected PeerID regex error")
	}

	badProf2 := config.DefaultProfileConfig()
	badProf2.Module.ClientNameBlacklist.BannedClientName = []string{`{"method":"REGEX","content":"["}`}
	if _, _, _, err := buildRules("", badProf2, nil, btn.NewClient(btn.Config{}), nil, nil); err == nil {
		t.Fatal("expected ClientName regex error")
	}

	badProf3 := config.DefaultProfileConfig()
	badProf3.Module.ExpressionRule.Enabled = true
	badProf3.Module.ExpressionRule.Scripts = []config.ExpressionScript{{Name: "bad", Enabled: true, Source: "1 +"}}
	if _, _, _, err := buildRules("", badProf3, nil, btn.NewClient(btn.Config{}), nil, nil); err == nil {
		t.Fatal("expected ExpressionRule compile error")
	}

	// run() error paths:
	// 1. corrupt config.yml
	badDir := t.TempDir()
	_ = os.MkdirAll(filepath.Join(badDir, "config"), 0o755)
	_ = os.WriteFile(filepath.Join(badDir, "config", "config.yml"), []byte(":::bad"), 0o644)
	if err := run(context.Background(), badDir, "", logger); err == nil {
		t.Fatal("expected run() error on bad config.yml")
	}

	// 2. corrupt profile.yml
	badProfDir := t.TempDir()
	_ = os.MkdirAll(filepath.Join(badProfDir, "config"), 0o755)
	_ = config.SaveYAML(filepath.Join(badProfDir, "config", "config.yml"), config.DefaultMainConfig())
	_ = os.WriteFile(filepath.Join(badProfDir, "config", "profile.yml"), []byte(":::bad"), 0o644)
	if err := run(context.Background(), badProfDir, "", logger); err == nil {
		t.Fatal("expected run() error on bad profile.yml")
	}

	// 3. invalid downloader type
	badDLDir := t.TempDir()
	badDLCfg := config.DefaultMainConfig()
	badDLCfg.Clients = map[string]config.DownloaderSettings{"x": {ID: "x", Type: "unknown-dl", Endpoint: "http://127.0.0.1"}}
	_ = config.SaveYAML(filepath.Join(badDLDir, "config", "config.yml"), badDLCfg)
	if err := run(context.Background(), badDLDir, "", logger); err == nil {
		t.Fatal("expected run() error on unknown downloader type")
	}

	// 4. invalid buildRules in profile.yml
	badRuleDir := t.TempDir()
	_ = config.SaveYAML(filepath.Join(badRuleDir, "config", "config.yml"), config.DefaultMainConfig())
	_ = config.SaveYAML(filepath.Join(badRuleDir, "config", "profile.yml"), badProf)
	if err := run(context.Background(), badRuleDir, "", logger); err == nil {
		t.Fatal("expected run() error on invalid rule regex")
	}

	// 5. invalid bind address
	badAddrDir := t.TempDir()
	badAddrCfg := config.DefaultMainConfig()
	badAddrCfg.Server.Address = "256.256.256.256"
	badAddrCfg.Server.HTTP = 99999
	_ = config.SaveYAML(filepath.Join(badAddrDir, "config", "config.yml"), badAddrCfg)
	if err := run(context.Background(), badAddrDir, "", logger); err == nil {
		t.Fatal("expected run() error on invalid listen address")
	}
}

func TestBuildRulesWithPTREnabled(t *testing.T) {
	prof := config.DefaultProfileConfig()
	prof.Module.PTRBlacklist.Enabled = true
	prof.Module.PTRBlacklist.PTRRules = []string{`{"method":"ENDS_WITH","content":".bad.example.com"}`}
	mods, sub, _, err := buildRules("", prof, nil, btn.NewClient(btn.Config{}), nil, nil)
	if err != nil || sub == nil || len(mods) < 11 {
		t.Fatalf("expected >=11 rules with PTR enabled, got len=%d err=%v", len(mods), err)
	}
}

func TestRunReloadAndHooks(t *testing.T) {
	// Reserve a free port briefly
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	mockSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/rules.txt":
			_, _ = w.Write([]byte("198.51.100.0/24\n"))
		case "/push":
			w.WriteHeader(http.StatusOK)
		case "/btn/config":
			_ = json.NewEncoder(w).Encode(map[string]any{"ability": map[string]any{}})
		case "/transmission/rpc":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"torrents": []map[string]any{
						{
							"id": 1, "hashString": "h1", "name": "iso", "totalSize": 1000, "percentDone": 1.0,
							"peers": []map[string]any{
								{"address": "203.0.113.10", "port": 51413, "clientName": "Xunlei 0.0.1.9", "progress": 0.1},
							},
						},
					},
				},
			})
		default:
			w.WriteHeader(http.StatusOK)
		}
	}))
	defer mockSrv.Close()

	dir := t.TempDir()
	cfg := config.DefaultMainConfig()
	cfg.Server.HTTP = port
	cfg.Server.Address = "127.0.0.1"
	cfg.Server.Token = "reload-tok"
	cfg.BTN.Enabled = true
	cfg.BTN.ConfigURL = mockSrv.URL + "/btn/config"
	cfg.Clients = map[string]config.DownloaderSettings{
		"tr1": {ID: "tr1", Name: "TR", Type: "transmission", Endpoint: mockSrv.URL + "/transmission/rpc"},
	}
	_ = config.SaveYAML(filepath.Join(dir, "config", "config.yml"), cfg)

	prof := config.DefaultProfileConfig()
	prof.CheckIntervalMillis = 30
	prof.Module.IPBlackRuleList.Enabled = true
	prof.Module.IPBlackRuleList.Rules = config.IPRuleSubscriptionList{
		{ID: "sub1", Enabled: true, Name: "TestSub", URL: mockSrv.URL + "/rules.txt"},
	}
	prof.Module.AutoRangeBan.Enabled = true
	_ = config.SaveYAML(filepath.Join(dir, "config", "profile.yml"), prof)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		done <- run(ctx, dir, "", slog.New(slog.NewTextHandler(io.Discard, nil)))
	}()

	// Poll /api/general/reload until server is up
	baseURL := "http://" + net.JoinHostPort("127.0.0.1", json.Number(string(rune(0))).String())
	_ = baseURL
	reqURL := "http://127.0.0.1:" + itoa(port) + "/api/general/reload"
	var reloaded bool
	for i := 0; i < 40; i++ {
		req, _ := http.NewRequest(http.MethodPost, reqURL, nil)
		req.Header.Set("Authorization", "Bearer reload-tok")
		resp, err := http.DefaultClient.Do(req)
		if err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				reloaded = true
				break
			}
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !reloaded {
		t.Fatal("failed to trigger /api/general/reload")
	}
	time.Sleep(80 * time.Millisecond)
	cancel()
	if err := <-done; err != nil {
		t.Fatalf("run() returned error: %v", err)
	}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}
