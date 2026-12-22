package storage

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestExtendedStorageTablesAndAnalytics(t *testing.T) {
	ctx := context.Background()
	st, err := OpenSQLite(filepath.Join(t.TempDir(), "ext.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer st.Close()

	// Metadata
	if v, err := st.GetMetadata(ctx, "missing", "def"); err != nil || v != "def" {
		t.Fatalf("GetMetadata default: v=%q err=%v", v, err)
	}
	if err := st.SetMetadata(ctx, "cursor", "123,456"); err != nil {
		t.Fatalf("SetMetadata: %v", err)
	}
	if v, err := st.GetMetadata(ctx, "cursor", ""); err != nil || v != "123,456" {
		t.Fatalf("GetMetadata: v=%q err=%v", v, err)
	}

	// PeerRecords & ClientAnalyse
	if err := st.UpsertPeerRecord(ctx, PeerRecord{
		Address: "203.0.113.10", TorrentID: 1, Downloader: "qb",
		PeerID: "-qB4600-", ClientName: "qBittorrent", Uploaded: 1000, Downloaded: 2000, LastFlags: "d u I",
	}); err != nil {
		t.Fatalf("UpsertPeerRecord: %v", err)
	}
	recs, total, err := st.ListPeerRecordsByIP(ctx, "203.0.113.10", 0, 0)
	if err != nil || total != 1 || len(recs) != 1 || recs[0].ClientName != "qBittorrent" {
		t.Fatalf("ListPeerRecordsByIP: total=%d len=%d err=%v", total, len(recs), err)
	}
	ca, err := st.ClientAnalyse(ctx, 0)
	if err != nil || len(ca) != 1 || ca[0].ClientName != "qBittorrent" {
		t.Fatalf("ClientAnalyse: %+v err=%v", ca, err)
	}

	// PeerConnectionMetrics
	nowMs := time.Now().Truncate(time.Hour).UnixMilli()
	if err := st.UpsertPeerConnectionMetric(ctx, PeerConnectionMetric{
		TimeframeAt: nowMs, Downloader: "qb", TotalConnections: 5, IncomingConnections: 2, FromDHT: 3, TCPSocket: 5,
	}); err != nil {
		t.Fatalf("UpsertPeerConnectionMetric: %v", err)
	}
	metrics, err := st.QueryPeerConnectionMetrics(ctx, nowMs-1000, nowMs+1000)
	if err != nil || len(metrics) != 1 || metrics[0].TotalConnections != 5 {
		t.Fatalf("QueryPeerConnectionMetrics: %+v err=%v", metrics, err)
	}

	// TrackedSwarm
	if err := st.UpsertTrackedSwarm(ctx, TrackedSwarmEntry{
		IP: "203.0.113.10", Port: 51413, InfoHash: "abc123", TorrentIsPrivate: true,
		TorrentSize: 1000, Downloader: "qb", ClientName: "qBittorrent",
	}); err != nil {
		t.Fatalf("UpsertTrackedSwarm: %v", err)
	}
	if cnt, err := st.CountTrackedSwarm(ctx); err != nil || cnt != 1 {
		t.Fatalf("CountTrackedSwarm: cnt=%d err=%v", cnt, err)
	}

	// RuleSubInfo & RuleSubLog
	if err := st.UpsertRuleSubInfo(ctx, RuleSubInfo{
		RuleID: "r1", Enabled: true, RuleName: "PBH-BTN", SubURL: "https://example.com/list.txt", LastUpdate: nowMs, EntCount: 42,
	}); err != nil {
		t.Fatalf("UpsertRuleSubInfo: %v", err)
	}
	if err := st.InsertRuleSubLog(ctx, RuleSubLog{RuleID: "r1", Count: 42}); err != nil {
		t.Fatalf("InsertRuleSubLog: %v", err)
	}
	logs1, err := st.ListRuleSubLogs(ctx, "r1", 0)
	if err != nil || len(logs1) != 1 || logs1[0].Count != 42 {
		t.Fatalf("ListRuleSubLogs(r1): %+v err=%v", logs1, err)
	}
	logsAll, err := st.ListRuleSubLogs(ctx, "", 10)
	if err != nil || len(logsAll) != 1 {
		t.Fatalf("ListRuleSubLogs(all): %+v err=%v", logsAll, err)
	}

	// Torrents list & lookup
	if _, err := st.UpsertTorrent(ctx, domain.Torrent{Hash: "deadbeef", Name: "Ubuntu ISO", Size: 4096}); err != nil {
		t.Fatalf("UpsertTorrent: %v", err)
	}
	tors, tTotal, err := st.ListTorrents(ctx, "Ubuntu", 0, 0)
	if err != nil || tTotal != 1 || len(tors) != 1 {
		t.Fatalf("ListTorrents(keyword): total=%d len=%d err=%v", tTotal, len(tors), err)
	}
	torsAll, tTotalAll, err := st.ListTorrents(ctx, "", 10, 0)
	if err != nil || tTotalAll != 1 || len(torsAll) != 1 {
		t.Fatalf("ListTorrents(all): total=%d len=%d err=%v", tTotalAll, len(torsAll), err)
	}
	got, err := st.GetTorrentByHash(ctx, "deadbeef")
	if err != nil || got == nil || got.Name != "Ubuntu ISO" {
		t.Fatalf("GetTorrentByHash: %+v err=%v", got, err)
	}
	if missing, err := st.GetTorrentByHash(ctx, "nope"); err != nil || missing != nil {
		t.Fatalf("GetTorrentByHash(missing): %+v err=%v", missing, err)
	}
}
