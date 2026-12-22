package storage

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestExtendedAuditQueries(t *testing.T) {
	ctx := context.Background()
	st, err := OpenSQLite(filepath.Join(t.TempDir(), "ext-queries.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()
	if err := st.EnsureMonitoringSchema(ctx); err != nil {
		t.Fatalf("EnsureMonitoringSchema: %v", err)
	}

	tid, err := st.UpsertTorrent(ctx, domain.Torrent{
		Hash: "deadbeef00112233",
		Name: "Ubuntu ISO",
		Size: 4096,
	})
	if err != nil || tid == 0 {
		t.Fatalf("UpsertTorrent: tid=%d err=%v", tid, err)
	}

	now := time.Now().UnixMilli()
	if err := st.UpsertPeerRecord(ctx, PeerRecord{
		Address:       "203.0.113.55",
		TorrentID:     tid,
		Downloader:    "qb-1",
		PeerID:        "-XL0012-",
		ClientName:    "Xunlei 0.0.1.2",
		Uploaded:      1000,
		Downloaded:    2000,
		LastFlags:     "D",
		FirstTimeSeen: now - 5000,
		LastTimeSeen:  now,
	}); err != nil {
		t.Fatalf("UpsertPeerRecord: %v", err)
	}

	if err := st.RecordBanHistory(ctx, domain.BanMetadata{
		Context:    "ClientNameBlacklist",
		Downloader: domain.DownloaderRef{ID: "qb-1", Name: "qBittorrent", Type: "qbittorrent"},
		Torrent:    domain.TorrentSummary{ID: "t1", Hash: "deadbeef00112233", Name: "Ubuntu ISO", Size: 4096},
		Peer: domain.PeerSummary{
			Address:    domain.PeerAddressRef{IP: "203.0.113.55", Port: 51413},
			PeerID:     "-XL0012-",
			ClientName: "Xunlei 0.0.1.2",
			Uploaded:   1000,
			Downloaded: 2000,
		},
		RuleName:    domain.FlexText("Xunlei"),
		Description: domain.FlexText("Leecher"),
		BanAt:       domain.EpochMillis(time.Now()),
		UnbanAt:     domain.EpochMillis(time.Now().Add(time.Hour)),
	}); err != nil {
		t.Fatalf("RecordBanHistory: %v", err)
	}

	if err := st.UpsertPeerConnectionMetric(ctx, PeerConnectionMetric{
		TimeframeAt:      now,
		Downloader:       "qb-1",
		TotalConnections: 17,
	}); err != nil {
		t.Fatalf("UpsertPeerConnectionMetric: %v", err)
	}

	sum, err := st.GetPeerSummaryByIP(ctx, "203.0.113.55")
	if err != nil || !sum.Found || sum.AccessCount != 1 || sum.BanCount != 1 {
		t.Fatalf("GetPeerSummaryByIP: %+v err=%v", sum, err)
	}

	ipLogs, ipTotal, err := st.QueryBanLogsByIP(ctx, "203.0.113.55", 0, 0)
	if err != nil || ipTotal != 1 || len(ipLogs) != 1 {
		t.Fatalf("QueryBanLogsByIP: len=%d total=%d err=%v", len(ipLogs), ipTotal, err)
	}

	tLogs, tTotal, err := st.QueryBanLogsByTorrentHash(ctx, "deadbeef00112233", 0, 0)
	if err != nil || tTotal != 1 || len(tLogs) != 1 {
		t.Fatalf("QueryBanLogsByTorrentHash: len=%d total=%d err=%v", len(tLogs), tTotal, err)
	}

	tPeers, tpTotal, err := st.ListPeerRecordsByTorrentHash(ctx, "deadbeef00112233", 0, 0)
	if err != nil || tpTotal != 1 || len(tPeers) != 1 {
		t.Fatalf("ListPeerRecordsByTorrentHash: len=%d total=%d err=%v", len(tPeers), tpTotal, err)
	}

	weekly, err := st.CountWeeklySessions(ctx)
	if err != nil || weekly != 17 {
		t.Fatalf("CountWeeklySessions: got %d err=%v", weekly, err)
	}

	ips, err := st.ListDistinctPeerIPs(ctx, 0)
	if err != nil || len(ips) != 1 || ips[0] != "203.0.113.55" {
		t.Fatalf("ListDistinctPeerIPs: got %v err=%v", ips, err)
	}
}
