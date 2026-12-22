package rule

import (
	"context"
	"encoding/json"
	"fmt"
	"net/netip"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/expr-lang/expr"
	"github.com/expr-lang/expr/vm"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

// RuleModule evaluates a single peer on a torrent and returns a CheckResult.
type RuleModule interface {
	Name() string
	Enabled() bool
	Check(ctx context.Context, downloaderID string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult
}

// MatchRule mirrors PeerBanHelper's JSON rule matcher syntax in profile.yml.
type MatchRule struct {
	Method  string     `json:"method"`
	Content string     `json:"content"`
	Min     *int       `json:"min,omitempty"`
	Max     *int       `json:"max,omitempty"`
	Hit     string     `json:"hit,omitempty"`  // TRUE (BAN), FALSE (SKIP), DEFAULT (NO_ACTION)
	Miss    string     `json:"miss,omitempty"` // same
	If      *MatchRule `json:"if,omitempty"`

	compiledRegex *regexp.Regexp
}

func ParseMatchRules(rawList []string) ([]*MatchRule, error) {
	out := make([]*MatchRule, 0, len(rawList))
	for _, raw := range rawList {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			continue
		}
		var r MatchRule
		if err := json.Unmarshal([]byte(raw), &r); err != nil {
			return nil, fmt.Errorf("parse match rule %q: %w", raw, err)
		}
		if err := r.compile(); err != nil {
			return nil, err
		}
		out = append(out, &r)
	}
	return out, nil
}

func (r *MatchRule) compile() error {
	r.Method = strings.ToUpper(strings.TrimSpace(r.Method))
	if r.Method == "REGEX" {
		re, err := regexp.Compile(r.Content)
		if err != nil {
			return fmt.Errorf("compile regex %q: %w", r.Content, err)
		}
		r.compiledRegex = re
	}
	if r.If != nil {
		return r.If.compile()
	}
	return nil
}

func (r *MatchRule) matches(target string) bool {
	if r.If != nil && !r.If.matches(target) {
		return false
	}
	switch r.Method {
	case "STARTS_WITH":
		return strings.HasPrefix(strings.ToLower(target), strings.ToLower(r.Content))
	case "ENDS_WITH":
		return strings.HasSuffix(strings.ToLower(target), strings.ToLower(r.Content))
	case "CONTAINS":
		return strings.Contains(strings.ToLower(target), strings.ToLower(r.Content))
	case "EQUALS":
		return strings.EqualFold(target, r.Content)
	case "REGEX":
		return r.compiledRegex != nil && r.compiledRegex.MatchString(target)
	case "LENGTH":
		l := len([]rune(target))
		if r.Min != nil && l < *r.Min {
			return false
		}
		if r.Max != nil && l > *r.Max {
			return false
		}
		return true
	default:
		return false
	}
}

func (r *MatchRule) Evaluate(target string) domain.PeerAction {
	matched := r.matches(target)
	code := r.Hit
	if !matched {
		code = r.Miss
		if code == "" {
			return domain.ActionNoAction
		}
	}
	switch strings.ToUpper(code) {
	case "", "TRUE":
		return domain.ActionBan
	case "FALSE":
		return domain.ActionSkip
	default:
		return domain.ActionNoAction
	}
}

// PeerIDBlacklist checks peer.PeerID against configured MatchRules.
type PeerIDBlacklist struct {
	enabled  bool
	duration time.Duration
	rules    []*MatchRule
}

func NewPeerIDBlacklist(cfg config.PeerIDBlacklistConfig, fallback time.Duration) (*PeerIDBlacklist, error) {
	rules, err := ParseMatchRules(cfg.BannedPeerID)
	if err != nil {
		return nil, err
	}
	return &PeerIDBlacklist{
		enabled:  cfg.Enabled,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		rules:    rules,
	}, nil
}

func (m *PeerIDBlacklist) Name() string  { return "PeerIdBlacklist" }
func (m *PeerIDBlacklist) Enabled() bool { return m.enabled }
func (m *PeerIDBlacklist) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.enabled || peer.PeerID == "" {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	for _, r := range m.rules {
		if act := r.Evaluate(peer.PeerID); act != domain.ActionNoAction {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    fmt.Sprintf("peer-id:%s:%s", r.Method, r.Content),
				Action:      act,
				Duration:    m.duration,
				Description: fmt.Sprintf("PeerID %q matched %s %q", peer.PeerID, r.Method, r.Content),
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// ClientNameBlacklist checks peer.ClientName against configured MatchRules.
type ClientNameBlacklist struct {
	enabled  bool
	duration time.Duration
	rules    []*MatchRule
}

func NewClientNameBlacklist(cfg config.ClientNameBlacklistConfig, fallback time.Duration) (*ClientNameBlacklist, error) {
	rules, err := ParseMatchRules(cfg.BannedClientName)
	if err != nil {
		return nil, err
	}
	return &ClientNameBlacklist{
		enabled:  cfg.Enabled,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		rules:    rules,
	}, nil
}

func (m *ClientNameBlacklist) Name() string  { return "ClientNameBlacklist" }
func (m *ClientNameBlacklist) Enabled() bool { return m.enabled }
func (m *ClientNameBlacklist) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.enabled || peer.ClientName == "" {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	for _, r := range m.rules {
		if act := r.Evaluate(peer.ClientName); act != domain.ActionNoAction {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    fmt.Sprintf("client-name:%s:%s", r.Method, r.Content),
				Action:      act,
				Duration:    m.duration,
				Description: fmt.Sprintf("ClientName %q matched %s %q", peer.ClientName, r.Method, r.Content),
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// IPBlackList checks peer IP against static CIDRs and blacklisted ports.
type IPBlackList struct {
	enabled  bool
	duration time.Duration
	prefixes []netip.Prefix
	ports    map[uint16]struct{}
}

func NewIPBlackList(cfg config.IPBlackListConfig, fallback time.Duration) *IPBlackList {
	var prefixes []netip.Prefix
	for _, raw := range cfg.IPs {
		raw = strings.TrimSpace(raw)
		if p, err := netip.ParsePrefix(raw); err == nil {
			prefixes = append(prefixes, p.Masked())
		} else if a, err := netip.ParseAddr(raw); err == nil {
			a = a.Unmap()
			prefixes = append(prefixes, netip.PrefixFrom(a, a.BitLen()))
		}
	}
	ports := make(map[uint16]struct{}, len(cfg.Ports))
	for _, port := range cfg.Ports {
		ports[port] = struct{}{}
	}
	return &IPBlackList{
		enabled:  cfg.Enabled,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		prefixes: prefixes,
		ports:    ports,
	}
}

func (m *IPBlackList) Name() string  { return "IPBlackList" }
func (m *IPBlackList) Enabled() bool { return m.enabled }
func (m *IPBlackList) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if _, hit := m.ports[peer.Port]; hit {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    fmt.Sprintf("port:%d", peer.Port),
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Peer port %d is in IPBlackList ports", peer.Port),
		}
	}
	for _, p := range m.prefixes {
		if p.Contains(peer.Address) {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    p.String(),
				Action:      domain.ActionBan,
				Duration:    m.duration,
				Description: fmt.Sprintf("Peer IP %s matched CIDR %s", peer.Address, p),
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// ProgressCheatBlocker detects fake progress, progress rewinds, and excessive upload consumption.
type ProgressCheatBlocker struct {
	cfg      config.ProgressCheatBlockerConfig
	duration time.Duration

	mu       sync.Mutex
	trackers map[pcbKey]*pcbState
}

type pcbKey struct {
	downloaderID string
	torrentHash  string
	prefix       netip.Prefix
}

type pcbState struct {
	lastReportProgress float64
	lastReportUploaded int64
	trackingUploaded   int64
	rewindCount        int
	diffCount          int
	firstSeen          time.Time
	lastSeen           time.Time
}

func NewProgressCheatBlocker(cfg config.ProgressCheatBlockerConfig, fallback time.Duration) *ProgressCheatBlocker {
	return &ProgressCheatBlocker{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		trackers: make(map[pcbKey]*pcbState),
	}
}

func (m *ProgressCheatBlocker) Name() string  { return "ProgressCheatBlocker" }
func (m *ProgressCheatBlocker) Enabled() bool { return m.cfg.Enabled }

func (m *ProgressCheatBlocker) Check(_ context.Context, downloaderID string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if torrent.Size <= 0 || torrent.Size < m.cfg.MinimumSize {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}

	prefixLen := m.cfg.IPV4PrefixLength
	if peer.Address.Is6() {
		prefixLen = m.cfg.IPV6PrefixLength
	}
	if prefixLen <= 0 || prefixLen > peer.Address.BitLen() {
		prefixLen = peer.Address.BitLen()
	}
	prefix := netip.PrefixFrom(peer.Address, prefixLen).Masked()
	key := pcbKey{downloaderID: downloaderID, torrentHash: torrent.Hash, prefix: prefix}

	now := time.Now()
	m.mu.Lock()
	defer m.mu.Unlock()

	st, exists := m.trackers[key]
	if !exists {
		st = &pcbState{
			lastReportProgress: peer.Progress,
			lastReportUploaded: peer.Uploaded,
			trackingUploaded:   peer.Uploaded,
			firstSeen:          now,
			lastSeen:           now,
		}
		m.trackers[key] = st
	} else {
		if peer.Uploaded >= st.lastReportUploaded {
			st.trackingUploaded += peer.Uploaded - st.lastReportUploaded
		} else {
			// Peer reconnected and reset session upload counter; add fresh uploaded bytes.
			st.trackingUploaded += peer.Uploaded
		}
		if m.cfg.RewindMaximumDifference > 0 && st.lastReportProgress-peer.Progress > m.cfg.RewindMaximumDifference {
			st.rewindCount++
		}
		st.lastReportUploaded = peer.Uploaded
		st.lastReportProgress = peer.Progress
		st.lastSeen = now
	}

	actualUploadedRatio := float64(st.trackingUploaded) / float64(torrent.Size)

	// 1. Excessive upload check (peer downloaded far more than 100% of the torrent from us alone).
	if m.cfg.BlockExcessiveClients && m.cfg.ExcessiveThreshold > 0 && actualUploadedRatio >= m.cfg.ExcessiveThreshold {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "pcb:excessive-upload",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Uploaded %.1f%% of torrent exceeds threshold %.1f%%", actualUploadedRatio*100, m.cfg.ExcessiveThreshold*100),
		}
	}

	// 2. Progress rewind check.
	if st.rewindCount > 0 {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "pcb:progress-rewind",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Peer progress rewound beyond allowed %.1f%%", m.cfg.RewindMaximumDifference*100),
		}
	}

	// 3. Fake progress difference check (actual uploaded ratio exceeds reported progress by > maximum-difference).
	if m.cfg.MaximumDifference > 0 && actualUploadedRatio-peer.Progress > m.cfg.MaximumDifference {
		st.diffCount++
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "pcb:fake-progress",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Uploaded ratio %.1f%% vs reported progress %.1f%% (diff > %.1f%%)", actualUploadedRatio*100, peer.Progress*100, m.cfg.MaximumDifference*100),
		}
	}

	return domain.CheckResult{Action: domain.ActionNoAction}
}

// ExpressionRule replaces AviatorScript with pre-compiled github.com/expr-lang/expr programs.
type ExpressionRule struct {
	enabled  bool
	duration time.Duration
	programs []compiledScript
}

type compiledScript struct {
	name    string
	program *vm.Program
}

type ExprEnv struct {
	DownloaderID string         `expr:"downloader"`
	Torrent      domain.Torrent `expr:"torrent"`
	Peer         domain.Peer    `expr:"peer"`
	IP           string         `expr:"ip"`
}

func NewExpressionRule(cfg config.ExpressionRuleConfig, fallback time.Duration) (*ExpressionRule, error) {
	var programs []compiledScript
	for _, s := range cfg.Scripts {
		if !s.Enabled || strings.TrimSpace(s.Source) == "" {
			continue
		}
		prog, err := expr.Compile(s.Source, expr.Env(ExprEnv{}), expr.AsBool())
		if err != nil {
			return nil, fmt.Errorf("compile expression script %q: %w", s.Name, err)
		}
		programs = append(programs, compiledScript{name: s.Name, program: prog})
	}
	return &ExpressionRule{
		enabled:  cfg.Enabled,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		programs: programs,
	}, nil
}

func (m *ExpressionRule) Name() string  { return "ExpressionRule" }
func (m *ExpressionRule) Enabled() bool { return m.enabled }
func (m *ExpressionRule) Check(_ context.Context, downloaderID string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.enabled || len(m.programs) == 0 {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	env := ExprEnv{
		DownloaderID: downloaderID,
		Torrent:      torrent,
		Peer:         peer,
		IP:           peer.Address.String(),
	}
	for _, sc := range m.programs {
		out, err := expr.Run(sc.program, env)
		if err != nil {
			continue
		}
		if hit, ok := out.(bool); ok && hit {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    "expr:" + sc.name,
				Action:      domain.ActionBan,
				Duration:    m.duration,
				Description: fmt.Sprintf("Expression script %q triggered ban", sc.name),
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}
