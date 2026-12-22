package banpipeline

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/netip"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

type zeroDurRule struct{}

func (zeroDurRule) Name() string  { return "ZeroDurRule" }
func (zeroDurRule) Enabled() bool { return true }
func (zeroDurRule) Check(_ context.Context, _ string, _ domain.Torrent, _ domain.Peer) domain.CheckResult {
	return domain.CheckResult{ModuleName: "ZeroDurRule", RuleName: "r", Action: domain.ActionBan, Duration: 0, Description: "zero dur"}
}

type failingSyncDL struct {
	id            string
	ignorePrivate bool
	torrents      []domain.Torrent
	peers         []domain.Peer
	setBanErr     error
}

func (f *failingSyncDL) ID() string                                                      { return f.id }
func (f *failingSyncDL) Name() string                                                    { return f.id }
func (f *failingSyncDL) Type() string                                                    { return "mock" }
func (f *failingSyncDL) Paused() bool                                                    { return false }
func (f *failingSyncDL) IgnorePrivate() bool                                             { return f.ignorePrivate }
func (f *failingSyncDL) Features() domain.FeatureFlag                                    { return 0 }
func (f *failingSyncDL) Login(context.Context) error                                     { return nil }
func (f *failingSyncDL) ListTorrents(context.Context) ([]domain.Torrent, error)          { return f.torrents, nil }
func (f *failingSyncDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) { return f.peers, nil }
func (f *failingSyncDL) SetBanList(context.Context, []netip.Prefix, []domain.BanMetadata, []domain.BanMetadata) error {
	return f.setBanErr
}
func (f *failingSyncDL) Stats(context.Context) (domain.DownloaderStats, error) {
	return domain.DownloaderStats{}, nil
}
func (f *failingSyncDL) Close() error { return nil }

func TestEngineExtraBranches(t *testing.T) {
	ctx := context.Background()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	prof := config.DefaultProfileConfig()

	// 1. LoadPersistedBans with persistBans=false -> nil
	dlMgr := downloader.NewManager()
	engNoPersist := NewEngine(logger, dlMgr, nil, prof, nil, false, nil)
	if err := engNoPersist.LoadPersistedBans(ctx); err != nil {
		t.Fatalf("LoadPersistedBans disabled: %v", err)
	}

	// 2. Private torrent skip, zero-duration rule fallback, expired ban eviction, SetBanList error, ManualBan default duration, closed-store warn/error branches
	store, err := storage.OpenSQLite(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	_ = store.Close() // closed store triggers LoadPersistedBans error + RecordBanHistory/SaveBanList warn + ManualBan error

	mockDL := &failingSyncDL{
		id:            "dl1",
		ignorePrivate: true,
		torrents: []domain.Torrent{
			{ID: "priv", Hash: "priv", Private: true},
			{ID: "pub", Hash: "pub", Private: false, Name: "public"},
		},
		peers: []domain.Peer{
			{Address: netip.MustParseAddr("203.0.113.77"), Port: 51413, ClientName: "Bad"},
		},
		setBanErr: errors.New("sync failed"),
	}
	dlMgr.RegisterFactory("mock", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return mockDL, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl1", Name: "dl1", Type: "mock", Endpoint: "http://127.0.0.1"})

	eng := NewEngine(logger, dlMgr, store, prof, []rule.RuleModule{zeroDurRule{}}, true, nil)

	// LoadPersistedBans on closed store returns error
	if err := eng.LoadPersistedBans(ctx); err == nil {
		t.Fatal("expected LoadPersistedBans error on closed store")
	}

	// Pre-seed an already-expired ban so RunBanWave increments sessionUnbans
	eng.BanList().Add(netip.MustParsePrefix("203.0.113.1/32"), domain.BanMetadata{
		BanAt:   domain.EpochMillis(time.Now().Add(-2 * time.Hour)),
		UnbanAt: domain.EpochMillis(time.Now().Add(-1 * time.Hour)),
	})

	eng.RunBanWave(ctx)
	if eng.Metrics().SessionUnbans < 1 {
		t.Fatalf("expected SessionUnbans >= 1, got %d", eng.Metrics().SessionUnbans)
	}

	// ManualBan with duration <= 0 (default duration) on closed store returns error
	if err := eng.ManualBan(ctx, "203.0.113.88", "manual", 0); err == nil {
		t.Fatal("expected ManualBan SaveBanList error on closed store")
	}
}
