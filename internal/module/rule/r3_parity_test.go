package rule

import (
	"context"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

type mockPCBStore struct {
	saved int
}

func (m *mockPCBStore) SavePCBState(_ context.Context, _, _, _ string, _ float64, _, _ int64, _, _ int, _, _, _, _, _ int64) error {
	m.saved++
	return nil
}

func TestRound3ParityFeatures(t *testing.T) {
	ctx := context.Background()
	tor := domain.Torrent{Hash: "h-r3", Size: 1000, CompletedSize: 500}

	// 1. ProgressCheatBlocker: cold-start, fast-pcb-test, ban-delay-window, persistence
	pcb := NewProgressCheatBlocker(config.ProgressCheatBlockerConfig{
		Enabled:                               true,
		MinimumSize:                           100,
		MaximumDifference:                     0.2,
		BanDelayWindowMillis:                  50,
		FastPCBTestPercentage:                 0.3,
		FastPCBTestBlockDuration:              1000,
		EnablePersist:                         true,
		BlockAbnormalColdStartClient:          true,
		BlockAbnormalColdStartClientThreshold: 0.5,
		BlockAbnormalColdStartClientMinSize:   500,
	}, time.Hour)
	st := &mockPCBStore{}
	pcb.SetStore(st)

	// Cold-start detection (>=50% uploaded, 0% progress)
	resCold := pcb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("10.0.0.1"), Uploaded: 600, Progress: 0})
	if resCold.Action != domain.ActionBan || resCold.RuleName != "pcb:cold-start" {
		t.Fatalf("expected pcb:cold-start ban, got %+v", resCold)
	}
	if st.saved == 0 {
		t.Fatal("expected PCB persistence callback to be invoked")
	}

	// Fast PCB disconnect test (>=30% uploaded, <30% progress, >0 progress so cold-start skipped)
	resFast := pcb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("10.0.0.2"), Uploaded: 350, Progress: 0.05})
	if resFast.Action != domain.ActionBanForDisconnect {
		t.Fatalf("expected ActionBanForDisconnect, got %+v", resFast)
	}

	// Ban delay window: first fake-progress check starts window, after window expires it bans
	resDelay1 := pcb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("10.0.0.2"), Uploaded: 400, Progress: 0.05})
	if resDelay1.Action != domain.ActionNoAction {
		t.Fatalf("expected NoAction while in ban-delay-window, got %+v", resDelay1)
	}
	time.Sleep(60 * time.Millisecond)
	resDelay2 := pcb.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("10.0.0.2"), Uploaded: 400, Progress: 0.05})
	if resDelay2.Action != domain.ActionBan || resDelay2.RuleName != "pcb:fake-progress" {
		t.Fatalf("expected pcb:fake-progress after delay window, got %+v", resDelay2)
	}

	// 2. MultiDialingBlocker: keep-hunting across torrents
	md := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled:            true,
		SubnetMaskLength:   24,
		TolerateNumIPv4:    1,
		CacheLifespanSec:   60,
		KeepHunting:        true,
		KeepHuntingTimeSec: 60,
	}, time.Hour)
	_ = md.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.1")})
	resMD := md.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("198.51.100.2")})
	if resMD.Action != domain.ActionBan {
		t.Fatalf("expected multi-dial ban, got %+v", resMD)
	}
	// Another IP in the same subnet on a DIFFERENT torrent should be hunted immediately
	resHunt := md.Check(ctx, "dl1", domain.Torrent{Hash: "other-torrent"}, domain.Peer{Address: netip.MustParseAddr("198.51.100.9")})
	if resHunt.Action != domain.ActionBan || resHunt.RuleName != "multi-dial-hunting:198.51.100.0/24" {
		t.Fatalf("expected keep-hunting ban on different torrent, got %+v", resHunt)
	}

	// 3. ExpressionRule.LoadScriptsFromDir
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "custom.av"), []byte(`peer.ClientName == "BadScriptClient"`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "ignored.txt"), []byte(`true`), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "broken.expr"), []byte(`(((syntax error`), 0o644)
	er, err := NewExpressionRule(config.ExpressionRuleConfig{Enabled: true}, time.Hour)
	if err != nil {
		t.Fatalf("NewExpressionRule: %v", err)
	}
	if err := er.LoadScriptsFromDir(dir); err != nil {
		t.Fatalf("LoadScriptsFromDir: %v", err)
	}
	if res := er.Check(ctx, "dl1", tor, domain.Peer{Address: netip.MustParseAddr("1.2.3.4"), ClientName: "BadScriptClient"}); res.Action != domain.ActionBan {
		t.Fatalf("expected ban from loaded .av script, got %+v", res)
	}
}

func TestRound3RuleEdgePaths(t *testing.T) {
	er, _ := NewExpressionRule(config.ExpressionRuleConfig{Enabled: true}, time.Hour)
	if err := er.LoadScriptsFromDir(filepath.Join(t.TempDir(), "does-not-exist")); err != nil {
		t.Fatalf("expected nil for missing dir, got %v", err)
	}
	subDir := filepath.Join(t.TempDir(), "s")
	_ = os.MkdirAll(filepath.Join(subDir, "nested"), 0o755)
	_ = os.WriteFile(filepath.Join(subDir, "empty.av"), []byte("   "), 0o644)
	if err := er.LoadScriptsFromDir(subDir); err != nil {
		t.Fatalf("LoadScriptsFromDir: %v", err)
	}

	// MultiDialingBlocker expired hunting entry cleanup
	md := NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled:            true,
		SubnetMaskLength:   24,
		TolerateNumIPv4:    5,
		KeepHunting:        true,
		KeepHuntingTimeSec: 0,
	}, time.Hour)
	md.hunted[netip.MustParsePrefix("198.51.100.0/24")] = time.Now().Add(-time.Second)
	res := md.Check(context.Background(), "dl1", domain.Torrent{Hash: "h"}, domain.Peer{Address: netip.MustParseAddr("198.51.100.1")})
	if res.Action != domain.ActionNoAction {
		t.Fatalf("expired hunt should not ban, got %+v", res)
	}
}
