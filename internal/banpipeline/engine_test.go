package banpipeline

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/netip"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

type fakeDL struct {
	id       string
	name     string
	paused   bool
	loginErr error
	torErr   error
	peerErr  error
	banErr   error
	torrents []domain.Torrent
	peers    []domain.Peer
	banned   []netip.Prefix
}

func (f *fakeDL) ID() string                     { return f.id }
func (f *fakeDL) Name() string                   { return f.name }
func (f *fakeDL) Type() string                   { return "qbittorrent" }
func (f *fakeDL) Endpoint() string               { return "http://127.0.0.1:8080" }
func (f *fakeDL) Paused() bool                   { return f.paused }
func (f *fakeDL) SetPaused(p bool)               { f.paused = p }
func (f *fakeDL) IgnorePrivate() bool            { return false }
func (f *fakeDL) Features() domain.FeatureFlag   { return 0 }
func (f *fakeDL) Login(context.Context) error    { return f.loginErr }
func (f *fakeDL) Close() error                   { return nil }
func (f *fakeDL) Stats(context.Context) (domain.DownloaderStats, error) {
	return domain.DownloaderStats{TotalUploaded: 1000, TotalDownloaded: 2000}, nil
}
func (f *fakeDL) ListTorrents(context.Context) ([]domain.Torrent, error) {
	return f.torrents, f.torErr
}
func (f *fakeDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) {
	return f.peers, f.peerErr
}
func (f *fakeDL) SetBanList(_ context.Context, full []netip.Prefix, _, _ []domain.BanMetadata) error {
	if f.banErr != nil {
		return f.banErr
	}
	f.banned = append([]netip.Prefix(nil), full...)
	return nil
}

type staticRule struct {
	name    string
	enabled bool
	action  domain.PeerAction
}

func (r staticRule) Name() string  { return r.name }
func (r staticRule) Enabled() bool { return r.enabled }
func (r staticRule) Check(_ context.Context, _ string, _ domain.Torrent, p domain.Peer) domain.CheckResult {
	if r.action == domain.ActionSkip && p.PeerID == "SKIPME" {
		return domain.CheckResult{ModuleName: r.name, RuleName: "skip", Action: domain.ActionSkip}
	}
	if r.action == domain.ActionBan && p.PeerID == "BANME" {
		return domain.CheckResult{ModuleName: r.name, RuleName: "ban", Action: domain.ActionBan, Duration: time.Hour, Description: "bad"}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

func TestBanListOperations(t *testing.T) {
	bl := NewBanList()
	p1 := netip.MustParsePrefix("203.0.113.10/32")
	p2 := netip.MustParsePrefix("198.51.100.0/24")
	now := time.Now()
	if !bl.Add(p1, domain.BanMetadata{UnbanAt: domain.EpochMillis(now.Add(time.Hour))}) {
		t.Fatal("first add should return true")
	}
	if bl.Add(p1, domain.BanMetadata{UnbanAt: domain.EpochMillis(now.Add(time.Hour))}) {
		t.Fatal("duplicate add should return false")
	}
	bl.Add(p2, domain.BanMetadata{UnbanAt: domain.EpochMillis(now.Add(-time.Minute))})
	if bl.Len() != 2 || !bl.Contains(netip.MustParseAddr("203.0.113.10")) || !bl.Contains(netip.MustParseAddr("198.51.100.42")) || bl.Contains(netip.MustParseAddr("8.8.8.8")) {
		t.Fatal("BanList Contains/Len mismatch")
	}
	exp := bl.RemoveExpired(now)
	if len(exp) != 1 || bl.Len() != 1 {
		t.Fatalf("RemoveExpired expected 1, got %d", len(exp))
	}
	if _, ok := bl.Remove(p1); !ok {
		t.Fatal("Remove p1 failed")
	}
	if _, ok := bl.Remove(p1); ok {
		t.Fatal("Remove missing should be false")
	}
	bl.Load(map[netip.Prefix]domain.BanMetadata{p1: {}})
	m, prefixes := bl.Snapshot()
	if len(m) != 1 || len(prefixes) != 1 {
		t.Fatal("Load/Snapshot mismatch")
	}
}

func TestEngineRunBanWaveAndManualOps(t *testing.T) {
	ctx := context.Background()
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	store, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	_ = store.EnsureMonitoringSchema(ctx)

	dlGood := &fakeDL{
		id: "dl-good", name: "Good",
		torrents: []domain.Torrent{{Hash: "h1", Name: "iso", Size: 1000}},
		peers: []domain.Peer{
			{Address: netip.MustParseAddr("203.0.113.10"), Port: 51413, PeerID: "BANME", Uploaded: 5000},
			{Address: netip.MustParseAddr("203.0.113.11"), Port: 51413, PeerID: "SKIPME"},
			{Address: netip.MustParseAddr("192.168.1.5"), Port: 51413, PeerID: "BANME"}, // ignored LAN
			{Address: netip.MustParseAddr("198.51.100.5"), Port: 51413, PeerID: "GOOD"},
		},
	}
	dlPaused := &fakeDL{id: "dl-paused", name: "Paused", paused: true}
	dlLoginFail := &fakeDL{id: "dl-login", name: "LoginFail", loginErr: errors.New("boom")}
	dlTorFail := &fakeDL{id: "dl-tor", name: "TorFail", torErr: errors.New("tor err")}
	dlPeerFail := &fakeDL{id: "dl-peer", name: "PeerFail", torrents: []domain.Torrent{{Hash: "h2"}}, peerErr: errors.New("peer err")}

	mgr := downloader.NewManager()
	for _, d := range []downloader.Downloader{dlGood, dlPaused, dlLoginFail, dlTorFail, dlPeerFail} {
		mgr.RegisterFactory(d.ID(), func(config.DownloaderSettings) (downloader.Downloader, error) { return d, nil })
		_ = mgr.Add(config.DownloaderSettings{ID: d.ID(), Name: d.Name(), Type: d.ID()})
	}

	prof := config.DefaultProfileConfig()
	prof.CheckIntervalMillis = 50
	prof.IgnorePeersFromAddresses = []string{"192.168.1.0/24", "10.0.0.1"}

	rules := []rule.RuleModule{
		staticRule{name: "Off", enabled: false, action: domain.ActionBan},
		staticRule{name: "Skipper", enabled: true, action: domain.ActionSkip},
		staticRule{name: "Banner", enabled: true, action: domain.ActionBan},
	}

	var logMu sync.Mutex
	var logs []string
	eng := NewEngine(logger, mgr, store, prof, rules, true, func(level, msg string) {
		logMu.Lock()
		logs = append(logs, level+":"+msg)
		logMu.Unlock()
	})

	if err := eng.LoadPersistedBans(ctx); err != nil {
		t.Fatal(err)
	}
	eng.RunBanWave(ctx)
	m := eng.Metrics()
	if m.ActiveBans != 1 || m.SessionBans != 1 || m.WastedTraffic != 5000 || m.BanWaves != 1 {
		t.Fatalf("unexpected metrics after wave: %+v", m)
	}
	if len(dlGood.banned) != 1 || dlGood.banned[0].Addr().String() != "203.0.113.10" {
		t.Fatalf("unexpected banned list: %+v", dlGood.banned)
	}

	// Reload persisted bans into a fresh engine
	eng2 := NewEngine(logger, mgr, store, prof, rules, true, nil)
	if err := eng2.LoadPersistedBans(ctx); err != nil || eng2.BanList().Len() != 1 {
		t.Fatalf("LoadPersistedBans reload failed: len=%d err=%v", eng2.BanList().Len(), err)
	}

	// ManualBan & ManualUnban
	if err := eng.ManualBan(ctx, "198.51.100.88", "manual", time.Hour); err != nil {
		t.Fatalf("ManualBan: %v", err)
	}
	if err := eng.ManualBan(ctx, "invalid-ip", "bad", time.Hour); err == nil {
		t.Fatal("expected ManualBan invalid ip error")
	}
	if ok, err := eng.ManualUnban(ctx, "198.51.100.88"); err != nil || !ok {
		t.Fatalf("ManualUnban: ok=%v err=%v", ok, err)
	}
	if ok, err := eng.ManualUnban(ctx, "198.51.100.88"); err != nil || ok {
		t.Fatalf("ManualUnban missing should be false")
	}
	if _, err := eng.ManualUnban(ctx, "invalid-ip"); err == nil {
		t.Fatal("expected ManualUnban invalid ip error")
	}

	// Run loop cancels cleanly
	runCtx, cancel := context.WithTimeout(ctx, 80*time.Millisecond)
	defer cancel()
	eng.Run(runCtx)
}
