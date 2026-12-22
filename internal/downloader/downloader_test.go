package downloader

import (
	"context"
	"errors"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

type stubDL struct {
	id       string
	name     string
	typ      string
	endpoint string
	paused   bool
	loginErr error
	closed   bool
}

func (s *stubDL) ID() string                                                      { return s.id }
func (s *stubDL) Name() string                                                    { return s.name }
func (s *stubDL) Type() string                                                    { return s.typ }
func (s *stubDL) Endpoint() string                                                { return s.endpoint }
func (s *stubDL) Paused() bool                                                    { return s.paused }
func (s *stubDL) SetPaused(p bool)                                                { s.paused = p }
func (s *stubDL) IgnorePrivate() bool                                             { return false }
func (s *stubDL) Features() domain.FeatureFlag                                    { return 0 }
func (s *stubDL) Login(context.Context) error                                     { return s.loginErr }
func (s *stubDL) ListTorrents(context.Context) ([]domain.Torrent, error)          { return nil, nil }
func (s *stubDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) { return nil, nil }
func (s *stubDL) SetBanList(context.Context, []netip.Prefix, []domain.BanMetadata, []domain.BanMetadata) error {
	return nil
}
func (s *stubDL) Stats(context.Context) (domain.DownloaderStats, error) {
	return domain.DownloaderStats{}, nil
}
func (s *stubDL) Close() error { s.closed = true; return nil }

func TestManagerLifecycleAndHelpers(t *testing.T) {
	mgr := NewManager()
	var created []*stubDL
	mgr.RegisterFactory("mock", func(cfg config.DownloaderSettings) (Downloader, error) {
		if cfg.Endpoint == "fail" {
			return nil, errors.New("bad endpoint")
		}
		d := &stubDL{id: cfg.ID, name: cfg.Name, typ: cfg.Type, endpoint: cfg.Endpoint, paused: cfg.Paused}
		if cfg.Name == "login-fail" {
			d.loginErr = errors.New("auth err")
		}
		created = append(created, d)
		return d, nil
	})

	if err := mgr.LoadFromConfig([]config.DownloaderSettings{
		{ID: "d1", Name: "One", Type: "mock", Endpoint: "http://127.0.0.1:8080"},
		{ID: "d2", Name: "Two", Type: "mock", Endpoint: "http://127.0.0.1:8081", Paused: true},
	}); err != nil {
		t.Fatalf("LoadFromConfig: %v", err)
	}
	if len(mgr.All()) != 2 {
		t.Fatalf("expected 2 downloaders, got %d", len(mgr.All()))
	}
	if dl, ok := mgr.Get("d1"); !ok || dl.Name() != "One" {
		t.Fatalf("Get d1 failed")
	}

	// Replace existing closes old
	if err := mgr.Add(config.DownloaderSettings{ID: "d1", Name: "OneUpdated", Type: "mock", Endpoint: "http://127.0.0.1:8080"}); err != nil {
		t.Fatalf("Add replace: %v", err)
	}
	if !created[0].closed {
		t.Fatal("expected replaced downloader to be closed")
	}

	// Unknown type & factory error
	if err := mgr.Add(config.DownloaderSettings{ID: "x", Type: "unknown"}); err == nil {
		t.Fatal("expected unknown type error")
	}
	if err := mgr.Add(config.DownloaderSettings{ID: "x", Type: "mock", Endpoint: "fail"}); err == nil {
		t.Fatal("expected factory error")
	}

	// Status tracking
	mgr.UpdateStatus("d1", "HEALTHY", "ok", 3, 12, true)
	st := mgr.Statuses()
	if len(st) != 2 {
		t.Fatalf("expected 2 statuses, got %d", len(st))
	}

	if len(mgr.Configs()) != 2 {
		t.Fatalf("expected 2 configs, got %d", len(mgr.Configs()))
	}
	if !mgr.ConsumeNeedsFullSync("d1") || mgr.ConsumeNeedsFullSync("d1") {
		t.Fatal("ConsumeNeedsFullSync mismatch")
	}
	// Remove & Close
	if !mgr.Remove("d2") || mgr.Remove("missing") {
		t.Fatal("Remove mismatch")
	}
	mgr.Close()
}
