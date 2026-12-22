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

func TestStorageErrorPathsAndEdgeCases(t *testing.T) {
	ctx := context.Background()

	// OpenSQLite mkdir error (parent is a regular file)
	tmp := t.TempDir()
	regFile := filepath.Join(tmp, "notadir")
	_ = os.WriteFile(regFile, []byte("x"), 0o644)
	if _, err := OpenSQLite(filepath.Join(regFile, "sub", "db.sqlite")); err == nil {
		t.Fatal("expected OpenSQLite mkdir error")
	}

	// parsePrefixOrAddr CIDR and invalid
	if p, err := parsePrefixOrAddr("198.51.100.0/24"); err != nil || p.String() != "198.51.100.0/24" {
		t.Fatalf("parsePrefixOrAddr CIDR failed: %v err=%v", p, err)
	}
	if _, err := parsePrefixOrAddr("not-an-ip"); err == nil {
		t.Fatal("expected parsePrefixOrAddr error on invalid input")
	}

	store, err := OpenSQLite(":memory:")
	if err != nil {
		t.Fatal(err)
	}

	// Insert corrupt rows into banlist to test LoadBanList skip branches
	_, _ = store.db.ExecContext(ctx, `INSERT INTO banlist(address, metadata) VALUES('bad-ip', '{}')`)
	_, _ = store.db.ExecContext(ctx, `INSERT INTO banlist(address, metadata) VALUES('203.0.113.1', '{bad-json')`)
	// Insert expired row
	_, _ = store.db.ExecContext(ctx, `INSERT INTO banlist(address, metadata) VALUES('203.0.113.2', '{"unbanAt":1}')`)
	loaded, err := store.LoadBanList(ctx, time.Now())
	if err != nil || len(loaded) != 0 {
		t.Fatalf("expected 0 valid rows, got %d err=%v", len(loaded), err)
	}

	// SaveBanList with CIDR prefix
	if err := store.SaveBanList(ctx, map[netip.Prefix]domain.BanMetadata{
		netip.MustParsePrefix("198.51.100.0/24"): {BanAt: domain.EpochMillis(time.Now()), UnbanAt: domain.EpochMillis(time.Now().Add(time.Hour))},
	}); err != nil {
		t.Fatalf("SaveBanList CIDR: %v", err)
	}

	// QueryBanLogs / QueryBanRanks default pagination (<=0)
	if _, _, err := store.QueryBanLogs(ctx, 0, 0); err != nil {
		t.Fatalf("QueryBanLogs default: %v", err)
	}
	if _, _, err := store.QueryBanRanks(ctx, 0, 0); err != nil {
		t.Fatalf("QueryBanRanks default: %v", err)
	}

	// Close DB and exercise all error return paths
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	if err := store.SaveBanList(ctx, nil); err == nil {
		t.Fatal("expected SaveBanList error on closed DB")
	}
	if _, err := store.LoadBanList(ctx, time.Now()); err == nil {
		t.Fatal("expected LoadBanList error on closed DB")
	}
	if err := store.RecordBanHistory(ctx, domain.BanMetadata{}); err == nil {
		t.Fatal("expected RecordBanHistory error on closed DB")
	}
	if _, _, err := store.QueryBanLogs(ctx, 1, 10); err == nil {
		t.Fatal("expected QueryBanLogs error on closed DB")
	}
	if _, err := store.TotalBanHistoryCount(ctx); err == nil {
		t.Fatal("expected TotalBanHistoryCount error on closed DB")
	}
	if err := store.RecordTrafficSample(ctx, "dl1", time.Now(), 1, 2); err == nil {
		t.Fatal("expected RecordTrafficSample error on closed DB")
	}
	if _, err := store.QueryTraffic(ctx, time.Now().Add(-time.Hour), time.Now()); err == nil {
		t.Fatal("expected QueryTraffic error on closed DB")
	}
	if _, err := store.CreateAlert(ctx, "INFO", "id", "t", "c"); err == nil {
		t.Fatal("expected CreateAlert error on closed DB")
	}
	if _, err := store.ListAlerts(ctx, true); err == nil {
		t.Fatal("expected ListAlerts error on closed DB")
	}
	if err := store.DismissAlert(ctx, 1); err == nil {
		t.Fatal("expected DismissAlert error on closed DB")
	}
	if err := store.DismissAllAlerts(ctx); err == nil {
		t.Fatal("expected DismissAllAlerts error on closed DB")
	}
	if _, _, err := store.QueryBanRanks(ctx, 1, 10); err == nil {
		t.Fatal("expected QueryBanRanks error on closed DB")
	}
	if _, err := store.QueryBanTrends(ctx, time.Now().AddDate(0, 0, -7), time.Now()); err == nil {
		t.Fatal("expected QueryBanTrends error on closed DB")
	}
}
