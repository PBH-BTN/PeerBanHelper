package rule

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

type ipRange struct {
	start netip.Addr
	end   netip.Addr
}

func (r ipRange) contains(addr netip.Addr) bool {
	if addr.Is4() != r.start.Is4() {
		return false
	}
	return r.start.Compare(addr) <= 0 && addr.Compare(r.end) <= 0
}

type ruleSubEntry struct {
	ruleID   string
	ruleName string
	prefixes []netip.Prefix
	ranges   []ipRange
}

type ipSubSnapshot struct {
	entries []ruleSubEntry
}

// IPBlackRuleList checks peer IPs against remote subscribed IP/CIDR/P2P-range lists
// with lock-free atomic snapshot hot-reloading.
type IPBlackRuleList struct {
	mu         sync.RWMutex
	cfg        config.IPBlackRuleListConfig
	duration   time.Duration
	httpClient *http.Client
	snapshot   atomic.Pointer[ipSubSnapshot]
}

func NewIPBlackRuleList(cfg config.IPBlackRuleListConfig, fallback time.Duration) *IPBlackRuleList {
	m := &IPBlackRuleList{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		httpClient: &http.Client{
			Timeout: 30 * time.Second,
		},
	}
	m.snapshot.Store(&ipSubSnapshot{})
	return m
}

func (m *IPBlackRuleList) Name() string  { return "IPBlackRuleList" }
func (m *IPBlackRuleList) Enabled() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.cfg.Enabled
}

// SetRules updates the live rule subscription list (e.g. after WebAPI edits).
func (m *IPBlackRuleList) SetRules(rules config.IPRuleSubscriptionList) {
	m.mu.Lock()
	m.cfg.Rules = append(config.IPRuleSubscriptionList(nil), rules...)
	m.mu.Unlock()
}

// RefreshAll fetches all enabled subscription URLs and atomically swaps the active ruleset.
// If an individual subscription fails, its previous entries are preserved.
func (m *IPBlackRuleList) RefreshAll(ctx context.Context) (totalEntries int, errs []error) {
	prev := m.snapshot.Load()
	prevByID := make(map[string]ruleSubEntry, len(prev.entries))
	for _, e := range prev.entries {
		prevByID[e.ruleID] = e
	}

	next := &ipSubSnapshot{}
	m.mu.RLock()
	rulesCopy := append(config.IPRuleSubscriptionList(nil), m.cfg.Rules...)
	m.mu.RUnlock()
	for _, sub := range rulesCopy {
		if !sub.Enabled || strings.TrimSpace(sub.URL) == "" {
			continue
		}
		prefixes, ranges, err := m.fetchOne(ctx, sub.URL)
		if err != nil {
			errs = append(errs, fmt.Errorf("rule sub %s (%s): %w", sub.ID, sub.Name, err))
			if old, ok := prevByID[sub.ID]; ok {
				next.entries = append(next.entries, old)
				totalEntries += len(old.prefixes) + len(old.ranges)
			}
			continue
		}
		next.entries = append(next.entries, ruleSubEntry{
			ruleID:   sub.ID,
			ruleName: sub.Name,
			prefixes: prefixes,
			ranges:   ranges,
		})
		totalEntries += len(prefixes) + len(ranges)
	}
	m.snapshot.Store(next)
	return totalEntries, errs
}

func (m *IPBlackRuleList) fetchOne(ctx context.Context, rawURL string) ([]netip.Prefix, []ipRange, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, nil, err
	}
	req.Header.Set("User-Agent", "PeerBanHelper-Go/9.7.0")
	resp, err := m.httpClient.Do(req)
	if err != nil {
		return nil, nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return ParseIPRuleStream(resp.Body)
}

// ParseIPRuleStream parses plain IP/CIDR lines as well as P2P range lines (e.g. "Desc:1.2.3.0-1.2.3.255").
func ParseIPRuleStream(r io.Reader) ([]netip.Prefix, []ipRange, error) {
	var (
		prefixes []netip.Prefix
		ranges   []ipRange
	)
	scanner := bufio.NewScanner(r)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "//") {
			continue
		}
		// Strip inline comments
		if idx := strings.Index(line, "#"); idx >= 0 {
			line = strings.TrimSpace(line[:idx])
		}
		if line == "" {
			continue
		}
		// Plain CIDR
		if p, err := netip.ParsePrefix(line); err == nil {
			prefixes = append(prefixes, p.Masked())
			continue
		}
		// Plain single IP
		if a, err := netip.ParseAddr(line); err == nil {
			a = a.Unmap()
			prefixes = append(prefixes, netip.PrefixFrom(a, a.BitLen()))
			continue
		}
		// P2P range format: "Description:startIP-endIP" or "startIP-endIP"
		rangePart := line
		if idx := strings.LastIndex(line, ":"); idx >= 0 && !strings.Contains(line[idx+1:], ":") {
			rangePart = strings.TrimSpace(line[idx+1:])
		}
		if dash := strings.Index(rangePart, "-"); dash > 0 {
			start, err1 := netip.ParseAddr(strings.TrimSpace(rangePart[:dash]))
			end, err2 := netip.ParseAddr(strings.TrimSpace(rangePart[dash+1:]))
			if err1 == nil && err2 == nil {
				start, end = start.Unmap(), end.Unmap()
				if start.Is4() == end.Is4() && start.Compare(end) <= 0 {
					ranges = append(ranges, ipRange{start: start, end: end})
				}
			}
		}
	}
	return prefixes, ranges, scanner.Err()
}

func (m *IPBlackRuleList) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	snap := m.snapshot.Load()
	if snap == nil {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	addr := peer.Address.Unmap()
	for _, sub := range snap.entries {
		for _, p := range sub.prefixes {
			if p.Contains(addr) {
				return domain.CheckResult{
					ModuleName:  m.Name(),
					RuleName:    fmt.Sprintf("sub:%s:%s", sub.ruleID, p.String()),
					Action:      domain.ActionBan,
					Duration:    m.duration,
					Description: fmt.Sprintf("Peer IP %s matched subscription %q (%s)", addr, sub.ruleName, p),
				}
			}
		}
		for _, rg := range sub.ranges {
			if rg.contains(addr) {
				return domain.CheckResult{
					ModuleName:  m.Name(),
					RuleName:    fmt.Sprintf("sub:%s:%s-%s", sub.ruleID, rg.start, rg.end),
					Action:      domain.ActionBan,
					Duration:    m.duration,
					Description: fmt.Sprintf("Peer IP %s matched subscription %q (%s-%s)", addr, sub.ruleName, rg.start, rg.end),
				}
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}
