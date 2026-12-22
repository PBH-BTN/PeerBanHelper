package rule

import (
	"context"
	"errors"
	"net/netip"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

type fakePTRResolver struct {
	records map[netip.Addr]string
	calls   int
}

func (f *fakePTRResolver) LookupPTR(_ context.Context, ip netip.Addr) (string, error) {
	f.calls++
	if v, ok := f.records[ip]; ok {
		return v, nil
	}
	return "", errors.New("nxdomain")
}

func TestPTRBlacklistParity(t *testing.T) {
	ctx := context.Background()
	resv := &fakePTRResolver{records: map[netip.Addr]string{
		netip.MustParseAddr("203.0.113.1"): "bad.cdn.example.net",
		netip.MustParseAddr("203.0.113.2"): "allow.cdn.example.net",
		netip.MustParseAddr("203.0.113.3"): "clean.isp.example.org",
	}}
	mod, err := NewPTRBlacklist(config.PTRBlacklistConfig{
		Enabled:     true,
		BanDuration: "1h",
		PTRRules: []string{
			`{"method":"ENDS_WITH","content":".cdn.example.net"}`,
			`{"method":"STARTS_WITH","content":"allow.","hit":"FALSE"}`,
		},
	}, time.Hour, resv)
	if err != nil {
		t.Fatalf("NewPTRBlacklist: %v", err)
	}
	if mod.Name() != "PTR Blacklist" || !mod.Enabled() || len(mod.PrintableRules()) != 2 {
		t.Fatalf("unexpected PTRBlacklist metadata: %s %v %v", mod.Name(), mod.Enabled(), mod.PrintableRules())
	}

	// Handshaking peer skipped
	if r := mod.Check(ctx, "qb", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("203.0.113.1")}); r.Action != domain.ActionNoAction {
		t.Fatalf("handshaking peer should not be checked: %+v", r)
	}

	// Ban hit + cache hit on 2nd call
	p1 := domain.Peer{Address: netip.MustParseAddr("203.0.113.1"), ClientName: "qB"}
	if r := mod.Check(ctx, "qb", domain.Torrent{}, p1); r.Action != domain.ActionBan {
		t.Fatalf("expected ActionBan for bad PTR, got %+v", r)
	}
	if r := mod.Check(ctx, "qb", domain.Torrent{}, p1); r.Action != domain.ActionBan || resv.calls != 1 {
		t.Fatalf("expected cached ban with calls=1, got %+v calls=%d", r, resv.calls)
	}

	// Whitelist (FALSE) overrides earlier ban rule
	p2 := domain.Peer{Address: netip.MustParseAddr("203.0.113.2"), ClientName: "qB"}
	if r := mod.Check(ctx, "qb", domain.Torrent{}, p2); r.Action != domain.ActionSkip {
		t.Fatalf("expected ActionSkip for whitelisted PTR, got %+v", r)
	}

	// Clean PTR & NXDOMAIN
	if r := mod.Check(ctx, "qb", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("203.0.113.3"), ClientName: "qB"}); r.Action != domain.ActionNoAction {
		t.Fatalf("expected NoAction for clean PTR, got %+v", r)
	}
	if r := mod.Check(ctx, "qb", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("203.0.113.4"), ClientName: "qB"}); r.Action != domain.ActionNoAction {
		t.Fatalf("expected NoAction for nxdomain, got %+v", r)
	}

	// Invalid rule syntax & disabled module
	if _, err := NewPTRBlacklist(config.PTRBlacklistConfig{Enabled: true, PTRRules: []string{"{bad"}}, time.Hour, resv); err == nil {
		t.Fatalf("expected parse error for invalid PTR rule")
	}
	modOff, _ := NewPTRBlacklist(config.PTRBlacklistConfig{Enabled: false}, time.Hour, nil)
	if r := modOff.Check(ctx, "qb", domain.Torrent{}, p1); r.Action != domain.ActionNoAction {
		t.Fatalf("disabled PTRBlacklist should return NoAction")
	}
}

func TestAntiVampireJavaParity(t *testing.T) {
	ctx := context.Background()
	av := NewAntiVampire(config.AntiVampireConfig{
		Enabled: true,
		Presets: config.AntiVampirePresetsConfig{Xunlei: config.AntiVampirePresetToggle{Enabled: true}},
	}, time.Hour)

	dlTor := domain.Torrent{Hash: "dl", Progress: 0.5}
	seedTor := domain.Torrent{Hash: "seed", Progress: 1.0}

	// Non-0019 Xunlei banned even while downloading
	if r := av.Check(ctx, "qb", dlTor, domain.Peer{PeerID: "-XL0012-xxx"}); r.Action != domain.ActionBan {
		t.Fatalf("non-0019 Xunlei should be banned while downloading: %+v", r)
	}
	// Xunlei 0019 / 0020 allowed while downloading, banned while seeding
	if r := av.Check(ctx, "qb", dlTor, domain.Peer{PeerID: "-XL0019-xxx"}); r.Action != domain.ActionNoAction {
		t.Fatalf("Xunlei 0019 should be allowed while downloading: %+v", r)
	}
	if r := av.Check(ctx, "qb", seedTor, domain.Peer{PeerID: "-XL0019-xxx"}); r.Action != domain.ActionBan {
		t.Fatalf("Xunlei 0019 should be banned while seeding: %+v", r)
	}
	if r := av.Check(ctx, "qb", dlTor, domain.Peer{ClientName: "Xunlei 0.0.2.0"}); r.Action != domain.ActionNoAction {
		t.Fatalf("Xunlei 0.0.2.0 clientName should be allowed while downloading: %+v", r)
	}
	if r := av.Check(ctx, "qb", seedTor, domain.Peer{ClientName: "Xunlei 0.0.2.0"}); r.Action != domain.ActionBan {
		t.Fatalf("Xunlei 0.0.2.0 clientName should be banned while seeding: %+v", r)
	}
	// Non-Xunlei allowed
	if r := av.Check(ctx, "qb", seedTor, domain.Peer{PeerID: "-qB4600-", ClientName: "qBittorrent"}); r.Action != domain.ActionNoAction {
		t.Fatalf("non-Xunlei should pass: %+v", r)
	}
}

func TestIdleConnectionDosJavaParity(t *testing.T) {
	ctx := context.Background()
	// Mode 1: ALWAYS_SEEDING ignores downloading torrents
	m1 := NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{
		Enabled: true, MaxAllowedIdleTimeMillis: 10, IdleSpeedThreshold: 64, ProtectMode: 1,
	}, time.Hour)
	p := domain.Peer{Address: netip.MustParseAddr("198.51.100.5"), Port: 51413}
	if r := m1.Check(ctx, "qb", domain.Torrent{Progress: 0.5}, p); r.Action != domain.ActionNoAction {
		t.Fatalf("mode 1 should skip downloading torrent")
	}

	// Mode 0: DETERMINED_BY_PEER_FLAGS skips downloading when flags empty or interested (d/D/u/U)
	m0 := NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{
		Enabled: true, MaxAllowedIdleTimeMillis: 20, IdleSpeedThreshold: 64,
		MinStatusChangePercentage: 0.5, ResetOnStatusChange: true, ProtectMode: 0,
	}, time.Hour)
	if r := m0.Check(ctx, "qb", domain.Torrent{Progress: 0.5}, p); r.Action != domain.ActionNoAction {
		t.Fatalf("mode 0 should skip downloading peer without flags")
	}
	if r := m0.Check(ctx, "qb", domain.Torrent{Progress: 0.5}, domain.Peer{Address: p.Address, Port: p.Port, Flags: "d"}); r.Action != domain.ActionNoAction {
		t.Fatalf("mode 0 should skip interested peer")
	}

	// Seeding torrent: first check starts timer, percentage change resets, then timeout bans
	seed := domain.Torrent{Progress: 1.0}
	_ = m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.1})
	// Progress jumped by 5% -> resets timer
	_ = m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.15})
	// Avg upload speed high -> resets timer
	_ = m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.15, Uploaded: 0})
	_ = m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.15, Uploaded: 1_000_000})
	// Now truly idle > 20ms -> ban
	_ = m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.15})
	time.Sleep(30 * time.Millisecond)
	if r := m0.Check(ctx, "qb", seed, domain.Peer{Address: p.Address, Port: p.Port, Progress: 0.15}); r.Action != domain.ActionBan {
		t.Fatalf("expected ActionBan after idle timeout, got %+v", r)
	}

	// OnPeersRetrieved removes stale entries after >5 misses
	_ = m0.Check(ctx, "qb", seed, p)
	for i := 0; i < 6; i++ {
		m0.OnPeersRetrieved(nil)
	}
	m0.mu.Lock()
	rem := len(m0.idleConnections)
	m0.mu.Unlock()
	if rem != 0 {
		t.Fatalf("expected stale idle entry evicted after 6 misses, got %d", rem)
	}
}
