package rule

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

// PeerNameBlackRuleList mirrors Java's module/impl/rule/PeerNameBlackRuleList.java.
// It subscribes to remote plain-text lists of banned client/peer names and matches peers against them.
type PeerNameBlackRuleList struct {
	mu      sync.RWMutex
	cfg     config.PeerNameBlackRuleListConfig
	banDur  time.Duration
	client  *http.Client
	entries []peerNameSubEntry
}

type peerNameSubEntry struct {
	subName string
	matcher *MatchRule
}

func NewPeerNameBlackRuleList(cfg config.PeerNameBlackRuleListConfig, globalBanDur time.Duration) *PeerNameBlackRuleList {
	return &PeerNameBlackRuleList{
		cfg:    cfg,
		banDur: config.ParseDurationOrDefault(cfg.BanDuration, globalBanDur),
		client: &http.Client{Timeout: 20 * time.Second},
	}
}

func (m *PeerNameBlackRuleList) Name() string       { return "Peer Name Blacklist Rule List" }
func (m *PeerNameBlackRuleList) ConfigName() string { return "peer-name-black-rule-list" }
func (m *PeerNameBlackRuleList) Enabled() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.cfg.Enabled
}
func (m *PeerNameBlackRuleList) ThreadSafe() bool { return true }

// SetRules updates the live subscription rule list (e.g., after WebAPI edits).
func (m *PeerNameBlackRuleList) SetRules(rules config.IPRuleSubscriptionList) {
	m.mu.Lock()
	m.cfg.Rules = append(config.IPRuleSubscriptionList(nil), rules...)
	m.mu.Unlock()
}

// RefreshAll downloads and compiles all enabled peer-name rule subscriptions.
func (m *PeerNameBlackRuleList) RefreshAll(ctx context.Context) (int, []error) {
	m.mu.RLock()
	rules := append(config.IPRuleSubscriptionList(nil), m.cfg.Rules...)
	m.mu.RUnlock()

	var compiled []peerNameSubEntry
	var errs []error
	for _, sub := range rules {
		if !sub.Enabled || strings.TrimSpace(sub.URL) == "" {
			continue
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, sub.URL, nil)
		if err != nil {
			errs = append(errs, err)
			continue
		}
		resp, err := m.client.Do(req)
		if err != nil {
			errs = append(errs, err)
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		_ = resp.Body.Close()
		if readErr != nil || resp.StatusCode < 200 || resp.StatusCode >= 300 {
			errs = append(errs, fmt.Errorf("fetch %s: status=%d err=%v", sub.URL, resp.StatusCode, readErr))
			continue
		}
		name := sub.Name
		if name == "" {
			name = sub.ID
		}
		for _, line := range strings.Split(string(body), "\n") {
			line = strings.TrimSpace(line)
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			var mr *MatchRule
			if strings.HasPrefix(line, "{") {
				list, perr := ParseMatchRules([]string{line})
				err = perr
				if perr == nil && len(list) > 0 {
					mr = list[0]
				}
			} else {
				mr = &MatchRule{Method: "CONTAINS", Content: line}
			}
			if err == nil && mr != nil {
				compiled = append(compiled, peerNameSubEntry{subName: name, matcher: mr})
			}
		}
	}

	m.mu.Lock()
	m.entries = compiled
	m.mu.Unlock()
	return len(compiled), errs
}

func (m *PeerNameBlackRuleList) Check(_ context.Context, _ string, _ domain.Torrent, p domain.Peer) domain.CheckResult {
	if !m.Enabled() || strings.TrimSpace(p.ClientName) == "" {
		return domain.CheckResult{Action: domain.ActionSkip}
	}
	m.mu.RLock()
	entries := m.entries
	m.mu.RUnlock()

	for _, e := range entries {
		if e.matcher.Evaluate(p.ClientName) == domain.ActionBan {
			return domain.CheckResult{
				Action:      domain.ActionBan,
				ModuleName:  m.Name(),
				RuleName:    e.subName,
				Description: fmt.Sprintf("Peer client %q matched subscribed rule list %q", p.ClientName, e.subName),
				Duration:    m.banDur,
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionSkip}
}
