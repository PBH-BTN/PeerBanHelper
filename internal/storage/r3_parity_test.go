package storage

import (
	"context"
	"path/filepath"
	"testing"
)

func TestRound3StorageVacuumAndPCBRange(t *testing.T) {
	ctx := context.Background()
	st, err := OpenSQLite(filepath.Join(t.TempDir(), "r3.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	defer st.Close()

	// Test PCBRange upsert & get with all Java V1_1 columns
	rec := PCBRangeRecord{
		Range:                    "203.0.113.0/24",
		TorrentID:                "hash-1",
		Downloader:               "qb1",
		LastReportProgress:       0.45,
		LastReportUploaded:       1024,
		TrackingUploadedIncrease: 2048,
		RewindCounter:            1,
		ProgressDifferenceCounter: 2,
		FirstTimeSeen:            1000,
		LastTimeSeen:             2000,
		BanDelayWindowEndAt:      3000,
		FastPCBTestExecuteAt:     4000,
		LastTorrentCompletedSize: 5000,
	}
	if err := st.UpsertPCBRange(ctx, rec); err != nil {
		t.Fatalf("UpsertPCBRange: %v", err)
	}
	got, err := st.GetPCBRange(ctx, rec.Range, rec.TorrentID, rec.Downloader)
	if err != nil || got == nil {
		t.Fatalf("GetPCBRange: got=%+v err=%v", got, err)
	}
	if got.BanDelayWindowEndAt != 3000 || got.FastPCBTestExecuteAt != 4000 || got.LastTorrentCompletedSize != 5000 {
		t.Fatalf("unexpected pcb_range fields: %+v", got)
	}
	missing, err := st.GetPCBRange(ctx, "none", "none", "none")
	if err != nil || missing != nil {
		t.Fatalf("expected nil for missing pcb_range, got %+v err=%v", missing, err)
	}

	// Test Vacuum
	if err := st.Vacuum(ctx); err != nil {
		t.Fatalf("Vacuum: %v", err)
	}
}

func TestRound3StorageClosedDBErrors(t *testing.T) {
	ctx := context.Background()
	st, err := OpenSQLite(filepath.Join(t.TempDir(), "closed2.db"))
	if err != nil {
		t.Fatalf("OpenSQLite: %v", err)
	}
	_ = st.Close()

	if err := st.Vacuum(ctx); err == nil {
		t.Fatal("expected Vacuum error on closed DB")
	}
	if _, err := st.GetPCBRange(ctx, "r", "t", "d"); err == nil {
		t.Fatal("expected GetPCBRange error on closed DB")
	}
	if err := st.UpsertPCBRange(ctx, PCBRangeRecord{Range: "r", TorrentID: "t", Downloader: "d"}); err == nil {
		t.Fatal("expected UpsertPCBRange error on closed DB")
	}
	if _, _, err := st.ListPeerRecordsByIP(ctx, "1.2.3.4", 10, 0); err == nil {
		t.Fatal("expected ListPeerRecordsByIP error on closed DB")
	}
	if _, err := st.ListTrackedSwarm(ctx, 10); err == nil {
		t.Fatal("expected ListTrackedSwarm error on closed DB")
	}
	if _, err := st.AnalyseBanHistoryByField(ctx, "rule", 10); err == nil {
		t.Fatal("expected AnalyseBanHistoryByField error on closed DB")
	}
}
