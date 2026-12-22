package banpipeline

import (
	"context"
	"log/slog"
	"net/netip"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

type observerRule struct {
	observed atomic.Int32
}

func (r *observerRule) Name() string        { return "observer-rule" }
func (r *observerRule) ConfigName() string  { return "observer-rule" }
func (r *observerRule) Enabled() bool       { return true }
func (r *observerRule) ThreadSafe() bool    { return true }
func (r *observerRule) OnPeersRetrieved(peers []domain.Peer) {
	r.observed.Add(int32(len(peers)))
}
func (r *observerRule) Check(_ context.Context, _ string, _ domain.Torrent, p domain.Peer) domain.CheckResult {
	if p.ClientName == "BadClient" {
		return domain.CheckResult{
			Action:      domain.ActionBan,
			ModuleName:  r.Name(),
			RuleName:    "bad-client",
			Description: "banned by observer test",
			Duration:    10 * time.Minute,
		}
	}
	return domain.CheckResult{Action: domain.ActionSkip}
}

func TestEnginePauseHooksObserverAndWhitelistReload(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "engine-hooks.db")
	st, err := storage.OpenSQLite(dbPath)
	if err != nil {
		t.Fatalf("open sqlite: %v", err)
	}
	defer st.Close()
	if err := st.EnsureMonitoringSchema(ctx); err != nil {
		t.Fatalf("ensure schema: %v", err)
	}

	dlMgr := downloader.NewManager()
	mockDL := &fakeDL{
		id:   "dl-hooks",
		name: "HookDL",
		torrents: []domain.Torrent{
			{ID: "t1", Hash: "hash1", Name: "TestTorrent", Size: 1024},
		},
		peers: []domain.Peer{
			{Address: netip.MustParseAddr("198.51.100.42"), Port: 51413, ClientName: "BadClient", Flags: "D"},
		},
	}
	dlMgr.RegisterFactory("mock", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return mockDL, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl-hooks", Name: "HookDL", Type: "mock"})

	prof := config.DefaultProfileConfig()
	prof.IgnorePeersFromAddresses = []string{"198.51.100.99"}

	obs := &observerRule{}
	eng := NewEngine(slog.Default(), dlMgr, st, prof, []rule.RuleModule{obs}, true, nil)

	var peersCalled, bansCalled, trafficCalled atomic.Int32
	eng.SetHooks(
		func(_ context.Context, _ string, _ domain.Torrent, peers []domain.Peer) {
			peersCalled.Add(int32(len(peers)))
		},
		func(_ context.Context, added []domain.BanMetadata) {
			bansCalled.Add(int32(len(added)))
		},
		func(_ context.Context, _ string, _, _ int64) {
			trafficCalled.Add(1)
		},
	)

	// 1. Paused engine skips RunBanWave completely
	eng.SetPaused(true)
	if !eng.Paused() {
		t.Fatal("expected engine paused")
	}
	eng.RunBanWave(ctx)
	if peersCalled.Load() != 0 || bansCalled.Load() != 0 {
		t.Fatal("expected paused engine to skip ban wave")
	}

	// 2. Unpause -> runs wave, invokes all 3 hooks + rule observer
	eng.SetPaused(false)
	eng.RunBanWave(ctx)
	if peersCalled.Load() != 1 || bansCalled.Load() != 1 || trafficCalled.Load() != 1 {
		t.Fatalf("expected all hooks fired, got peers=%d bans=%d traffic=%d",
			peersCalled.Load(), bansCalled.Load(), trafficCalled.Load())
	}
	if obs.observed.Load() != 1 {
		t.Fatalf("expected observer OnPeersRetrieved called once, got %d", obs.observed.Load())
	}

	// 3. LoadPersistedBans filters whitelisted IPs
	wlPrefix := netip.MustParsePrefix("198.51.100.99/32")
	keepPrefix := netip.MustParsePrefix("198.51.100.88/32")
	now := time.Now()
	if err := st.SaveBanList(ctx, map[netip.Prefix]domain.BanMetadata{
		wlPrefix:   {Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "198.51.100.99"}}, BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(now.Add(time.Hour))},
		keepPrefix: {Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "198.51.100.88"}}, BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(now.Add(time.Hour))},
	}); err != nil {
		t.Fatalf("save banlist: %v", err)
	}

	eng2 := NewEngine(slog.Default(), dlMgr, st, prof, nil, true, nil)
	if err := eng2.LoadPersistedBans(ctx); err != nil {
		t.Fatalf("LoadPersistedBans: %v", err)
	}
	if eng2.BanList().Contains(netip.MustParseAddr("198.51.100.99")) {
		t.Fatal("expected whitelisted IP to be filtered on LoadPersistedBans")
	}
	if !eng2.BanList().Contains(netip.MustParseAddr("198.51.100.88")) {
		t.Fatal("expected non-whitelisted IP to remain banned")
	}
}

func TestEngineReloadProfileAndManualBanHistory(t *testing.T) {
	ctx := context.Background()
	st, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "reload.db"))
	if err != nil {
		t.Fatalf("open sqlite: %v", err)
	}
	defer st.Close()
	_ = st.EnsureMonitoringSchema(ctx)

	prof := config.DefaultProfileConfig()
	eng := NewEngine(slog.Default(), downloader.NewManager(), st, prof, nil, true, nil)

	if err := eng.ManualBan(ctx, "203.0.113.88", "manual test", time.Hour); err != nil {
		t.Fatalf("ManualBan: %v", err)
	}
	logs, total, err := st.QueryBanLogsByIP(ctx, "203.0.113.88", 10, 0)
	if err != nil || total != 1 || len(logs) != 1 {
		t.Fatalf("expected persisted manual ban log, got total=%d err=%v", total, err)
	}

	newProf := config.DefaultProfileConfig()
	newProf.IgnorePeersFromAddresses = []string{"198.51.100.0/24", "203.0.113.1"}
	eng.ReloadProfile(newProf, []rule.RuleModule{&observerRule{}})
	if !eng.isIgnored(netip.MustParseAddr("198.51.100.42")) || !eng.isIgnored(netip.MustParseAddr("203.0.113.1")) {
		t.Fatal("expected ReloadProfile to update ignoreCIDRs")
	}
}
