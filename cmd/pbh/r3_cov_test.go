package main

import (
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

func TestPCBStoreAdapter(t *testing.T) {
	ctx := context.Background()
	nilAdapter := pcbStoreAdapter{}
	if err := nilAdapter.SavePCBState(ctx, "1.2.3.0/24", "h1", "dl1", 0.5, 100, 200, 0, 1, 1000, 2000, 0, 0, 500); err != nil {
		t.Fatalf("nil adapter should succeed: %v", err)
	}

	st, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "pcb.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()

	adapter := pcbStoreAdapter{store: st}
	if err := adapter.SavePCBState(ctx, "1.2.3.0/24", "h1", "dl1", 0.5, 100, 200, 1, 2, 1000, 2000, 3000, 4000, 500); err != nil {
		t.Fatalf("SavePCBState: %v", err)
	}
	got, err := st.GetPCBRange(ctx, "1.2.3.0/24", "h1", "dl1")
	if err != nil || got == nil || got.BanDelayWindowEndAt != 3000 {
		t.Fatalf("unexpected persisted PCB record: %+v err=%v", got, err)
	}
}

func TestRunWithPeerNameSubAndReload(t *testing.T) {
	ruleSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("BadClient*\n"))
	}))
	defer ruleSrv.Close()

	dir := t.TempDir()
	mainCfg, err := config.LoadOrCreateMain(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateMain: %v", err)
	}
	mainCfg.Server.HTTP = 19897
	mainCfg.Server.Token = "run-tok"
	mainCfg.Persist.BanLogsKeepDays = 30
	mainCfg.Persist.VacuumIntervalDay = 7
	if err := config.SaveMainConfig(filepath.Join(dir, "config", "config.yml"), mainCfg); err != nil {
		t.Fatalf("SaveMainConfig: %v", err)
	}

	profCfg, err := config.LoadOrCreateProfile(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateProfile: %v", err)
	}
	profCfg.Module.IPBlackRuleList.Enabled = true
	profCfg.Module.IPBlackRuleList.Rules = config.IPRuleSubscriptionList{{ID: "ip1", Name: "IP1", URL: ruleSrv.URL, Enabled: true}}
	profCfg.Module.PeerNameBlackRuleList.Enabled = true
	profCfg.Module.PeerNameBlackRuleList.CheckInterval = 50
	profCfg.Module.PeerNameBlackRuleList.Rules = config.IPRuleSubscriptionList{
		{ID: "pn1", Name: "PN1", URL: ruleSrv.URL, Enabled: true},
	}
	if err := config.SaveProfileConfig(filepath.Join(dir, "config", "profile.yml"), profCfg); err != nil {
		t.Fatalf("SaveProfileConfig: %v", err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 600*time.Millisecond)
	defer cancel()
	go func() {
		time.Sleep(150 * time.Millisecond)
		req, _ := http.NewRequest(http.MethodPost, "http://127.0.0.1:19897/api/general/reload", nil)
		req.Header.Set("Authorization", "Bearer run-tok")
		if resp, err := http.DefaultClient.Do(req); err == nil {
			_ = resp.Body.Close()
		}
		cancel()
	}()
	if err := run(ctx, dir, "", slog.Default()); err != nil {
		t.Fatalf("run: %v", err)
	}
}
