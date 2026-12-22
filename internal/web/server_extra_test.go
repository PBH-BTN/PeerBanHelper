package web

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

type nonFlusherWriter struct {
	header http.Header
	code   int
}

func (w *nonFlusherWriter) Header() http.Header         { return w.header }
func (w *nonFlusherWriter) Write(b []byte) (int, error) { return len(b), nil }
func (w *nonFlusherWriter) WriteHeader(statusCode int)  { w.code = statusCode }

type onePeerDL struct{ mockWebDL }

func (o *onePeerDL) ListTorrents(context.Context) ([]domain.Torrent, error) {
	return []domain.Torrent{{ID: "t1", Hash: "t1", Name: "iso"}}, nil
}
func (o *onePeerDL) ListPeers(context.Context, domain.Torrent) ([]domain.Peer, error) {
	return []domain.Peer{{Address: netip.MustParseAddr("203.0.113.99"), Port: 1234}}, nil
}

func TestWebServerExtraEdgeBranches(t *testing.T) {
	ctx := context.Background()
	store, err := storage.OpenSQLite(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()

	dlMgr := downloader.NewManager()
	dlMgr.RegisterFactory("mock", func(c config.DownloaderSettings) (downloader.Downloader, error) {
		return &onePeerDL{mockWebDL{id: c.ID, name: c.Name, typ: c.Type}}, nil
	})
	_ = dlMgr.Add(config.DownloaderSettings{ID: "dl1", Name: "MyQB", Type: "mock"})

	// Record a ban log for dl1 so handleBanLogs enriches downloader Name/Type
	_ = store.RecordBanHistory(ctx, domain.BanMetadata{
		Downloader: domain.DownloaderRef{ID: "dl1"},
		Peer:       domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.99", Port: 1234}},
		Torrent:    domain.TorrentSummary{Hash: "t1", Name: "iso"},
		BanAt:      domain.EpochMillis(time.Now()),
		UnbanAt:    domain.EpochMillis(time.Now().Add(time.Hour)),
	})

	prof := config.DefaultProfileConfig()
	eng := banpipeline.NewEngine(slog.New(slog.NewTextHandler(io.Discard, nil)), dlMgr, store, prof, nil, true, nil)
	eng.RunBanWave(ctx) // populates PeersChecked > 0 so handleCounter computes blockRate

	cfg := config.DefaultMainConfig()
	cfg.Server.Token = "tok"
	broker := NewLogBroker(10)
	srv := NewServer(cfg, t.TempDir(), dlMgr, eng, store, broker, OptionalServices{})
	h := srv.Handler()

	// handleBanLogs enriches downloader name
	if rr := doReq(t, h, http.MethodGet, "/api/bans/logs", "tok", nil); rr.Code != http.StatusOK {
		t.Fatalf("ban logs: %d", rr.Code)
	}
	// handleCounter with PeersChecked > 0
	if rr := doReq(t, h, http.MethodGet, "/api/statistic/counter", "tok", nil); rr.Code != http.StatusOK {
		t.Fatalf("counter: %d", rr.Code)
	}
	// handleLogsLive with non-Flusher ResponseWriter -> 500
	nf := &nonFlusherWriter{header: make(http.Header)}
	req := httptest.NewRequest(http.MethodGet, "/api/logs/live", nil)
	req.Header.Set("Authorization", "Bearer tok")
	h.ServeHTTP(nf, req)
	if nf.code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on non-flusher, got %d", nf.code)
	}
}
