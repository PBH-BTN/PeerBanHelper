package banpipeline

import (
	"context"
	"net/netip"
	"sync"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
)

func TestEngineConcurrentReloadAndEvaluateRules(t *testing.T) {
	prof := config.DefaultProfileConfig()
	ipRule := rule.NewIPBlackList(config.IPBlackListConfig{Enabled: true, IPs: []string{"198.51.100.7"}}, time.Hour)
	eng := NewEngine(nil, downloader.NewManager(), nil, prof, []rule.RuleModule{ipRule}, false, nil)

	ctx := context.Background()
	res := eng.evaluateRules(ctx, "dl1", domain.Torrent{Hash: "h1"}, domain.Peer{Address: netip.MustParseAddr("198.51.100.7")})
	if res.Action != domain.ActionBan {
		t.Fatalf("expected ban from evaluateRules, got %+v", res)
	}

	// Concurrent ReloadProfile + RunBanWave + isIgnored + evaluateRules under -race
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 10; j++ {
				eng.ReloadProfile(prof, []rule.RuleModule{ipRule})
				_ = eng.isIgnored(netip.MustParseAddr("127.0.0.1"))
				_ = eng.evaluateRules(ctx, "dl1", domain.Torrent{Hash: "h1"}, domain.Peer{Address: netip.MustParseAddr("198.51.100.8")})
			}
		}()
	}
	wg.Wait()
}
