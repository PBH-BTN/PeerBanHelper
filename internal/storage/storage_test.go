package storage

import (
	"context"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestResolveSQLitePath(t *testing.T) {
	dir := t.TempDir()
	if got := ResolveSQLitePath(dir, "/custom/db.sqlite"); got != "/custom/db.sqlite" {
		t.Fatalf("explicit path ignored: %s", got)
	}
	wantNT := filepath.Join(dir, "persist", "peerbanhelper-nt.db")
	if got := ResolveSQLitePath(dir, ""); got != wantNT {
		t.Fatalf("fresh dir got %s, want %s", got, wantNT)
	}
	// Even if a legacy peerbanhelper.db exists, ResolveSQLitePath uses peerbanhelper-nt.db and never touches it
	legacyPath := filepath.Join(dir, "persist", "peerbanhelper.db")
	_ = os.MkdirAll(filepath.Dir(legacyPath), 0o755)
	_ = os.WriteFile(legacyPath, []byte("untouched"), 0o644)
	if got := ResolveSQLitePath(dir, ""); got != wantNT {
		t.Fatalf("with legacy file got %s, want %s", got, wantNT)
	}
	if data, err := os.ReadFile(legacyPath); err != nil || string(data) != "untouched" {
		t.Fatalf("legacy db should remain untouched: %q err=%v", data, err)
	}
}

func TestStoreCRUDAndMonitoring(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "persist", "peerbanhelper-nt.db")
	store, err := OpenSQLite(dbPath)
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer store.Close()

	if err := store.EnsureMonitoringSchema(ctx); err != nil {
		t.Fatalf("EnsureMonitoringSchema: %v", err)
	}

	now := time.Now().UTC()
	p1 := netip.MustParsePrefix("203.0.113.10/32")
	p2 := netip.MustParsePrefix("203.0.113.20/32")
	active := map[netip.Prefix]domain.BanMetadata{
		p1: {
			Context:        "PeerIdBlacklist",
			Downloader:     domain.DownloaderRef{ID: "dl-1", Name: "qB", Type: "qbittorrent"},
			BanAt:          domain.EpochMillis(now),
			UnbanAt:        domain.EpochMillis(now.Add(time.Hour)),
			Torrent:        domain.TorrentSummary{Hash: "aaa111", Name: "Ubuntu", Size: 1024, Progress: 0.5},
			Peer:           domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.10", Port: 51413}, PeerID: "-HP0001-", ClientName: "HP", Uploaded: 500, Downloaded: 10, Progress: 0.1, Flags: "u"},
			RuleName:       "STARTS_WITH:-hp",
			Description:    "Matched -hp",
			StructuredData: map[string]any{"k": "v"},
		},
		p2: {
			Context:    "Expired",
			Downloader: domain.DownloaderRef{ID: "dl-1", Name: "qB", Type: "qbittorrent"},
			BanAt:      domain.EpochMillis(now.Add(-2 * time.Hour)),
			UnbanAt:    domain.EpochMillis(now.Add(-time.Hour)), // expired
			Torrent:    domain.TorrentSummary{Hash: "aaa111", Name: "Ubuntu", Size: 1024},
			Peer:       domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.20", Port: 51414}},
		},
	}

	if err := store.SaveBanList(ctx, active); err != nil {
		t.Fatalf("SaveBanList: %v", err)
	}
	loaded, err := store.LoadBanList(ctx, now)
	if err != nil || len(loaded) != 1 {
		t.Fatalf("LoadBanList expected 1 active, got %d err=%v", len(loaded), err)
	}

	// Record history (2 records for same torrent + 1 for new torrent)
	if err := store.RecordBanHistory(ctx, active[p1]); err != nil {
		t.Fatalf("RecordBanHistory 1: %v", err)
	}
	if err := store.RecordBanHistory(ctx, active[p1]); err != nil {
		t.Fatalf("RecordBanHistory 2: %v", err)
	}
	m2 := active[p2]
	m2.BanAt = domain.EpochMillis(now)
	m2.Torrent.Hash = "bbb222"
	if err := store.RecordBanHistory(ctx, m2); err != nil {
		t.Fatalf("RecordBanHistory 3: %v", err)
	}

	cnt, err := store.TotalBanHistoryCount(ctx)
	if err != nil || cnt != 3 {
		t.Fatalf("CountBanHistory = %d err=%v", cnt, err)
	}
	logs, total, err := store.QueryBanLogs(ctx, 0, 0)
	if err != nil || total != 3 || len(logs) != 3 {
		t.Fatalf("ListBanLogs = %d/%d err=%v", len(logs), total, err)
	}
	ranks, rtotal, err := store.QueryBanRanks(ctx, 0, 0)
	if err != nil || rtotal != 2 || len(ranks) != 2 || ranks[0].PeerIP != "203.0.113.10" || ranks[0].Count != 2 {
		t.Fatalf("QueryBanRanks = %+v total=%d err=%v", ranks, rtotal, err)
	}
	trends, err := store.QueryBanTrends(ctx, now.Add(-24*time.Hour), now.Add(time.Hour))
	if err != nil || len(trends) == 0 {
		t.Fatalf("QueryBanTrends = %+v err=%v", trends, err)
	}

	// Traffic journal insert + update + counter reset (< upStart)
	if err := store.RecordTrafficSample(ctx, "dl-1", now, 1000, 2000); err != nil {
		t.Fatal(err)
	}
	if err := store.RecordTrafficSample(ctx, "dl-1", now, 1500, 2600); err != nil {
		t.Fatal(err)
	}
	if err := store.RecordTrafficSample(ctx, "dl-1", now, 200, 300); err != nil {
		t.Fatal(err)
	}
	buckets, err := store.QueryTraffic(ctx, now.Add(-2*time.Hour), now.Add(2*time.Hour))
	if err != nil || len(buckets) != 1 {
		t.Fatalf("QueryTraffic = %+v err=%v", buckets, err)
	}

	// Alerts CRUD
	aid, err := store.CreateAlert(ctx, "WARN", "id-1", "Title", "Body")
	if err != nil || aid == 0 {
		t.Fatalf("CreateAlert: %d %v", aid, err)
	}
	_, _ = store.CreateAlert(ctx, "INFO", "id-2", "Title2", "Body2")
	unread, err := store.ListAlerts(ctx, true)
	if err != nil || len(unread) != 2 {
		t.Fatalf("ListAlerts unread = %d %v", len(unread), err)
	}
	if err := store.DismissAlert(ctx, aid); err != nil {
		t.Fatal(err)
	}
	if err := store.DismissAllAlerts(ctx); err != nil {
		t.Fatal(err)
	}
	allAlerts, err := store.ListAlerts(ctx, false)
	if err != nil || len(allAlerts) != 2 {
		t.Fatalf("ListAlerts all = %d %v", len(allAlerts), err)
	}
}
