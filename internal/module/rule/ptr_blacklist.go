package rule

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

// PTRResolver abstracts reverse DNS PTR lookup (matching Java DNSLookup.ptr).
type PTRResolver interface {
	LookupPTR(ctx context.Context, ip netip.Addr) (string, error)
}

type netPTRResolver struct{}

func (netPTRResolver) LookupPTR(ctx context.Context, ip netip.Addr) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	names, err := net.DefaultResolver.LookupAddr(ctx, ip.Unmap().String())
	if err != nil || len(names) == 0 {
		return "", err
	}
	return strings.TrimSuffix(names[0], "."), nil
}

type ptrCacheEntry struct {
	res       domain.CheckResult
	expiresAt time.Time
}

// PTRBlacklist mirrors Java's PTRBlacklist.java rule module.
type PTRBlacklist struct {
	cfg      config.PTRBlacklistConfig
	duration time.Duration
	rules    []*MatchRule
	resolver PTRResolver
	cacheTTL time.Duration

	mu    sync.Mutex
	cache map[netip.Addr]ptrCacheEntry
}

func NewPTRBlacklist(cfg config.PTRBlacklistConfig, fallback time.Duration, resolver PTRResolver) (*PTRBlacklist, error) {
	rules, err := ParseMatchRules(cfg.PTRRules)
	if err != nil {
		return nil, err
	}
	if resolver == nil {
		resolver = netPTRResolver{}
	}
	return &PTRBlacklist{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		rules:    rules,
		resolver: resolver,
		cacheTTL: 10 * time.Minute,
		cache:    make(map[netip.Addr]ptrCacheEntry),
	}, nil
}

func (m *PTRBlacklist) Name() string  { return "PTR Blacklist" }
func (m *PTRBlacklist) Enabled() bool { return m.cfg.Enabled }

func (m *PTRBlacklist) PrintableRules() []string {
	out := make([]string, 0, len(m.rules))
	for _, r := range m.rules {
		out = append(out, fmt.Sprintf("%s:%s", r.Method, r.Content))
	}
	return out
}

func (m *PTRBlacklist) Check(ctx context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || len(m.rules) == 0 || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if peer.IsHandshaking() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	ip := peer.Address.Unmap()
	now := time.Now()

	m.mu.Lock()
	if ent, ok := m.cache[ip]; ok && now.Before(ent.expiresAt) {
		m.mu.Unlock()
		return ent.res
	}
	m.mu.Unlock()

	ptr, err := m.resolver.LookupPTR(ctx, ip)
	res := domain.CheckResult{Action: domain.ActionNoAction}
	if err == nil && ptr != "" {
		var finalRes domain.CheckResult
		for _, r := range m.rules {
			act := r.Evaluate(ptr)
			if act == domain.ActionSkip {
				finalRes = domain.CheckResult{Action: domain.ActionSkip, ModuleName: m.Name(), RuleName: "ptr-whitelist"}
				break
			}
			if act == domain.ActionBan {
				finalRes = domain.CheckResult{
					ModuleName:  m.Name(),
					RuleName:    fmt.Sprintf("ptr:%s:%s", r.Method, r.Content),
					Action:      domain.ActionBan,
					Duration:    m.duration,
					Description: fmt.Sprintf("PTR %q matched rule %s:%s", ptr, r.Method, r.Content),
				}
			}
		}
		res = finalRes
	}

	m.mu.Lock()
	m.cache[ip] = ptrCacheEntry{res: res, expiresAt: now.Add(m.cacheTTL)}
	m.mu.Unlock()
	return res
}
