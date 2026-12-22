package rule

import (
	"context"
	"encoding/json"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/expr-lang/expr"
	"github.com/expr-lang/expr/vm"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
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
	asns     map[int64]struct{}
	regions  map[string]struct{}
	cities   map[string]struct{}
	netTypes map[string]struct{}
	ipdb     *ipdb.Manager
}

// SetIPDB attaches an IPDB manager for ASN/Region/City/NetType checks.
func (m *IPBlackList) SetIPDB(mgr *ipdb.Manager) { m.ipdb = mgr }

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
	asns := make(map[int64]struct{}, len(cfg.ASNs))
	for _, raw := range cfg.ASNs {
		if a, err := strconv.ParseInt(strings.TrimSpace(raw), 10, 64); err == nil && a > 0 {
			asns[a] = struct{}{}
		}
	}
	regions := make(map[string]struct{}, len(cfg.Regions))
	for _, r := range cfg.Regions {
		if r = strings.ToUpper(strings.TrimSpace(r)); r != "" {
			regions[r] = struct{}{}
		}
	}
	cities := make(map[string]struct{}, len(cfg.Cities))
	for _, c := range cfg.Cities {
		if c = strings.ToLower(strings.TrimSpace(c)); c != "" {
			cities[c] = struct{}{}
		}
	}
	netTypes := make(map[string]struct{}, len(cfg.NetType))
	for nt, enabled := range cfg.NetType {
		if enabled {
			if nt = strings.ToLower(strings.TrimSpace(nt)); nt != "" {
				netTypes[nt] = struct{}{}
			}
		}
	}
	return &IPBlackList{
		enabled:  cfg.Enabled,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		prefixes: prefixes,
		ports:    ports,
		asns:     asns,
		regions:  regions,
		cities:   cities,
		netTypes: netTypes,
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
	if m.ipdb != nil && (len(m.asns) > 0 || len(m.regions) > 0 || len(m.cities) > 0 || len(m.netTypes) > 0) {
		if info := m.ipdb.Lookup(peer.Address); info != nil {
			if _, hit := m.asns[int64(info.ASN)]; info.ASN != 0 && hit {
				return domain.CheckResult{ModuleName: m.Name(), RuleName: fmt.Sprintf("asn:%d", info.ASN), Action: domain.ActionBan, Duration: m.duration, Description: fmt.Sprintf("Peer ASN %d is blacklisted", info.ASN)}
			}
			if _, hit := m.regions[strings.ToUpper(info.CountryISO)]; info.CountryISO != "" && hit {
				return domain.CheckResult{ModuleName: m.Name(), RuleName: "region:" + info.CountryISO, Action: domain.ActionBan, Duration: m.duration, Description: fmt.Sprintf("Peer region %s is blacklisted", info.CountryISO)}
			}
			if _, hit := m.cities[strings.ToLower(info.City)]; info.City != "" && hit {
				return domain.CheckResult{ModuleName: m.Name(), RuleName: "city:" + info.City, Action: domain.ActionBan, Duration: m.duration, Description: fmt.Sprintf("Peer city %s is blacklisted", info.City)}
			}
			if _, hit := m.netTypes[strings.ToLower(info.NetType)]; info.NetType != "" && hit {
				return domain.CheckResult{ModuleName: m.Name(), RuleName: "net-type:" + info.NetType, Action: domain.ActionBan, Duration: m.duration, Description: fmt.Sprintf("Peer net-type %s is blacklisted", info.NetType)}
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// PCBStore is an optional persistence backend (backed by storage.Store pcb_range table).
type PCBStore interface {
	SavePCBState(ctx context.Context, rng, torrentID, downloader string, progress float64, uploaded, tracking int64, rewind, diff int, firstSeen, lastSeen, banDelayEnd, fastTestAt, completed int64) error
}

// ProgressCheatBlocker detects fake progress, progress rewinds, excessive upload consumption,
// cold-start anomalies, fast-PCB disconnect testing, and supports ban-delay windows & persistence.
type ProgressCheatBlocker struct {
	cfg      config.ProgressCheatBlockerConfig
	duration time.Duration
	store    PCBStore

	mu       sync.Mutex
	trackers map[pcbKey]*pcbState
}

type pcbKey struct {
	downloaderID string
	torrentHash  string
	prefix       netip.Prefix
}

type pcbState struct {
	lastReportProgress  float64
	lastReportUploaded  int64
	trackingUploaded    int64
	rewindCount         int
	diffCount           int
	firstSeen           time.Time
	lastSeen            time.Time
	banDelayWindowEndAt time.Time
	fastPCBTested       bool
	fastPCBTestAt       time.Time
}

func NewProgressCheatBlocker(cfg config.ProgressCheatBlockerConfig, fallback time.Duration) *ProgressCheatBlocker {
	return &ProgressCheatBlocker{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		trackers: make(map[pcbKey]*pcbState),
	}
}

func (m *ProgressCheatBlocker) SetStore(st PCBStore) {
	m.mu.Lock()
	m.store = st
	m.mu.Unlock()
}

func (m *ProgressCheatBlocker) Name() string  { return "ProgressCheatBlocker" }
func (m *ProgressCheatBlocker) Enabled() bool { return m.cfg.Enabled }

func (m *ProgressCheatBlocker) persistLocked(ctx context.Context, key pcbKey, st *pcbState, torrent domain.Torrent) {
	if !m.cfg.EnablePersist || m.store == nil {
		return
	}
	var delayEnd, fastAt int64
	if !st.banDelayWindowEndAt.IsZero() {
		delayEnd = st.banDelayWindowEndAt.UnixMilli()
	}
	if !st.fastPCBTestAt.IsZero() {
		fastAt = st.fastPCBTestAt.UnixMilli()
	}
	_ = m.store.SavePCBState(ctx, key.prefix.String(), key.torrentHash, key.downloaderID,
		st.lastReportProgress, st.lastReportUploaded, st.trackingUploaded,
		st.rewindCount, st.diffCount, st.firstSeen.UnixMilli(), st.lastSeen.UnixMilli(),
		delayEnd, fastAt, torrent.CompletedSize)
}

func (m *ProgressCheatBlocker) Check(ctx context.Context, downloaderID string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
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
	defer m.persistLocked(ctx, key, st, torrent)

	actualUploadedRatio := float64(st.trackingUploaded) / float64(torrent.Size)

	// 0. Abnormal cold-start client detection on large torrents.
	if m.cfg.BlockAbnormalColdStartClient && m.cfg.BlockAbnormalColdStartClientThreshold > 0 {
		minSize := m.cfg.BlockAbnormalColdStartClientMinSize
		if minSize <= 0 {
			minSize = m.cfg.MinimumSize
		}
		if torrent.Size >= minSize && peer.Progress == 0 && actualUploadedRatio >= m.cfg.BlockAbnormalColdStartClientThreshold {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    "pcb:cold-start",
				Action:      domain.ActionBan,
				Duration:    m.duration,
				Description: fmt.Sprintf("Cold-start peer reported 0%% progress after %.1f%% uploaded", actualUploadedRatio*100),
			}
		}
	}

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

	// 3. Fast PCB disconnect test (temporary disconnect to force peer progress refresh).
	if m.cfg.FastPCBTestPercentage > 0 && !st.fastPCBTested && actualUploadedRatio >= m.cfg.FastPCBTestPercentage && peer.Progress < m.cfg.FastPCBTestPercentage {
		st.fastPCBTested = true
		st.fastPCBTestAt = now
		dur := time.Duration(m.cfg.FastPCBTestBlockDuration) * time.Millisecond
		if dur <= 0 {
			dur = 15 * time.Second
		}
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "pcb:fast-disconnect-test",
			Action:      domain.ActionBanForDisconnect,
			Duration:    dur,
			Description: fmt.Sprintf("Fast PCB disconnect test at %.1f%% uploaded", actualUploadedRatio*100),
		}
	}

	// 4. Fake progress difference check (with optional ban-delay-window).
	if m.cfg.MaximumDifference > 0 && actualUploadedRatio-peer.Progress > m.cfg.MaximumDifference {
		st.diffCount++
		if m.cfg.BanDelayWindowMillis > 0 {
			if st.banDelayWindowEndAt.IsZero() {
				st.banDelayWindowEndAt = now.Add(time.Duration(m.cfg.BanDelayWindowMillis) * time.Millisecond)
				return domain.CheckResult{Action: domain.ActionNoAction}
			}
			if now.Before(st.banDelayWindowEndAt) {
				return domain.CheckResult{Action: domain.ActionNoAction}
			}
		}
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "pcb:fake-progress",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Uploaded ratio %.1f%% vs reported progress %.1f%% (diff > %.1f%%)", actualUploadedRatio*100, peer.Progress*100, m.cfg.MaximumDifference*100),
		}
	}
	st.banDelayWindowEndAt = time.Time{}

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

// LoadScriptsFromDir loads additional expression scripts from `<data>/scripts/*.av` or `*.expr`.
func (m *ExpressionRule) LoadScriptsFromDir(dir string) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		ext := strings.ToLower(filepath.Ext(e.Name()))
		if ext != ".av" && ext != ".expr" {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(dir, e.Name()))
		if err != nil {
			continue
		}
		source := strings.TrimSpace(string(raw))
		if source == "" {
			continue
		}
		prog, err := expr.Compile(source, expr.Env(ExprEnv{}), expr.AsBool())
		if err != nil {
			continue
		}
		m.programs = append(m.programs, compiledScript{name: e.Name(), program: prog})
	}
	return nil
}
