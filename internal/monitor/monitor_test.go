package monitor

import (
	"context"
	"net/netip"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

func TestMonitorServiceAllFourModules(t *testing.T) {
	ctx := context.Background()
	st, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "mon.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer st.Close()

	// Nil store safe no-op
	nilSvc := NewService(nil)
	_ = nilSvc.RecordTraffic(ctx, "qb", 10, 20)
	_ = nilSvc.OnPeersRetrieved(ctx, "qb", domain.Torrent{}, nil)

	svc := NewService(st)
	if err := svc.RecordTraffic(ctx, "qb", 1024, 2048); err != nil {
		t.Fatalf("RecordTraffic: %v", err)
	}
	peers := []domain.Peer{
		{Address: netip.MustParseAddr("203.0.113.1"), Port: 6881, PeerID: "-qB4600-", ClientName: "qB", Flags: "I D u O H E P", Uploaded: 500, Downloaded: 800},
		{Address: netip.MustParseAddr("203.0.113.2"), Port: 6882, PeerID: "-TR4000-", ClientName: "TR", Flags: "d U X e", Uploaded: 100, Downloaded: 200},
		{Address: netip.MustParseAddr("203.0.113.3"), Port: 6883, PeerID: "-DE2000-", ClientName: "DE", Flags: "L"},
		{Address: netip.MustParseAddr("203.0.113.4"), Port: 6884, PeerID: "-LT2000-", ClientName: "LT", Flags: ""},
		{Address: netip.Addr{}}, // invalid skipped
	}
	if err := svc.OnPeersRetrieved(ctx, "qb", domain.Torrent{Hash: "h1", Size: 1000, Progress: 0.5}, peers); err != nil {
		t.Fatalf("OnPeersRetrieved: %v", err)
	}
	cnt, err := st.CountTrackedSwarm(ctx)
	if err != nil || cnt != 4 {
		t.Fatalf("expected 4 tracked swarm entries, got %d err=%v", cnt, err)
	}
	metrics, err := st.QueryPeerConnectionMetrics(ctx, time.Now().Add(-2*time.Hour).UnixMilli(), time.Now().Add(2*time.Hour).UnixMilli())
	if err != nil || len(metrics) != 1 || metrics[0].TotalConnections != 4 || metrics[0].IncomingConnections != 1 || metrics[0].FromDHT != 1 || metrics[0].FromPEX != 1 || metrics[0].FromLSD != 1 || metrics[0].FromTrackerOrOther != 1 || metrics[0].UTPSocket != 1 || metrics[0].TCPSocket != 3 {
		t.Fatalf("unexpected metrics: %+v err=%v", metrics, err)
	}
}
