package rule

import (
	"context"
	"fmt"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

// MultiDialingBlocker detects multiple distinct IPs from the same subnet connecting to
// the same torrent within a sliding window (PCDN / multi-dial hunting).
type MultiDialingBlocker struct {
	cfg      config.MultiDialingBlockerConfig
	duration time.Duration

	mu      sync.Mutex
	buckets map[mdKey]map[netip.Addr]time.Time
}

type mdKey struct {
	torrentHash string
	subnet      netip.Prefix
}

func NewMultiDialingBlocker(cfg config.MultiDialingBlockerConfig, fallback time.Duration) *MultiDialingBlocker {
	return &MultiDialingBlocker{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		buckets:  make(map[mdKey]map[netip.Addr]time.Time),
	}
}

func (m *MultiDialingBlocker) Name() string  { return "MultiDialingBlocker" }
func (m *MultiDialingBlocker) Enabled() bool { return m.cfg.Enabled }

func (m *MultiDialingBlocker) Check(_ context.Context, _ string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	prefixLen := m.cfg.SubnetMaskLength
	if peer.Address.Is6() {
		prefixLen = m.cfg.SubnetMaskV6Length
	}
	if prefixLen <= 0 || prefixLen > peer.Address.BitLen() {
		if peer.Address.Is4() {
			prefixLen = 24
		} else {
			prefixLen = 64
		}
	}
	threshold := m.cfg.TolerateNumIPs
	if threshold <= 0 {
		threshold = 3
	}
	window := time.Duration(m.cfg.CacheLifespanSec) * time.Second
	if window <= 0 {
		window = 24 * time.Hour
	}

	addr := peer.Address.Unmap()
	subnet := netip.PrefixFrom(addr, prefixLen).Masked()
	key := mdKey{torrentHash: torrent.Hash, subnet: subnet}
	now := time.Now()

	m.mu.Lock()
	defer m.mu.Unlock()

	seen := m.buckets[key]
	if seen == nil {
		seen = make(map[netip.Addr]time.Time)
		m.buckets[key] = seen
	}
	// Evict expired observations
	for ip, ts := range seen {
		if now.Sub(ts) > window {
			delete(seen, ip)
		}
	}
	seen[addr] = now

	if len(seen) > threshold {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    fmt.Sprintf("multi-dial:%s", subnet),
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Subnet %s had %d distinct IPs on torrent (limit %d)", subnet, len(seen), threshold),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// AutoRangeBan bans peers whose subnet already contains >= threshold active banned IPs.
type AutoRangeBan struct {
	cfg            config.AutoRangeBanConfig
	duration       time.Duration
	activePrefixes func() []netip.Prefix
}

func NewAutoRangeBan(cfg config.AutoRangeBanConfig, fallback time.Duration, activePrefixes func() []netip.Prefix) *AutoRangeBan {
	return &AutoRangeBan{
		cfg:            cfg,
		duration:       config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		activePrefixes: activePrefixes,
	}
}

func (m *AutoRangeBan) Name() string  { return "AutoRangeBan" }
func (m *AutoRangeBan) Enabled() bool { return m.cfg.Enabled }

func (m *AutoRangeBan) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() || m.activePrefixes == nil {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	prefixLen := m.cfg.IPV4Prefix
	if peer.Address.Is6() {
		prefixLen = m.cfg.IPV6Prefix
	}
	if prefixLen <= 0 || prefixLen > peer.Address.BitLen() {
		if peer.Address.Is4() {
			prefixLen = 24
		} else {
			prefixLen = 64
		}
	}
	threshold := m.cfg.Threshold
	if threshold <= 0 {
		threshold = 3
	}

	addr := peer.Address.Unmap()
	subnet := netip.PrefixFrom(addr, prefixLen).Masked()
	bannedInSubnet := 0
	for _, p := range m.activePrefixes() {
		if subnet.Contains(p.Addr().Unmap()) {
			bannedInSubnet++
		}
	}
	if bannedInSubnet >= threshold {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    fmt.Sprintf("auto-range-ban:%s", subnet),
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Subnet %s already has %d banned peers (threshold %d)", subnet, bannedInSubnet, threshold),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// IdleConnectionDosProtection disconnects or bans peers holding idle connections
// with negligible transfer speed for longer than MaxAllowedIdleTime.
type IdleConnectionDosProtection struct {
	cfg      config.IdleConnectionDosProtectionConfig
	duration time.Duration

	mu        sync.Mutex
	idleSince map[idleKey]time.Time
}

type idleKey struct {
	downloaderID string
	torrentHash  string
	addr         netip.Addr
}

func NewIdleConnectionDosProtection(cfg config.IdleConnectionDosProtectionConfig, fallback time.Duration) *IdleConnectionDosProtection {
	return &IdleConnectionDosProtection{
		cfg:       cfg,
		duration:  config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		idleSince: make(map[idleKey]time.Time),
	}
}

func (m *IdleConnectionDosProtection) Name() string  { return "IdleConnectionDosProtection" }
func (m *IdleConnectionDosProtection) Enabled() bool { return m.cfg.Enabled }

func (m *IdleConnectionDosProtection) Check(_ context.Context, downloaderID string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	// Completed seeders on completed torrents or peers meeting min speed are not idle DoS.
	if peer.Progress >= 1.0 && torrent.Progress >= 1.0 {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	minSpeed := m.cfg.MinStatusChangeSpeedBytes
	if minSpeed <= 0 {
		minSpeed = 1024 // 1 KiB/s
	}
	maxIdle := time.Duration(m.cfg.MaxAllowedIdleTimeSec) * time.Second
	if maxIdle <= 0 {
		maxIdle = 10 * time.Minute
	}

	key := idleKey{downloaderID: downloaderID, torrentHash: torrent.Hash, addr: peer.Address.Unmap()}
	now := time.Now()

	m.mu.Lock()
	defer m.mu.Unlock()

	if peer.UploadSpeed >= minSpeed || peer.DownloadSpeed >= minSpeed {
		delete(m.idleSince, key)
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	since, ok := m.idleSince[key]
	if !ok {
		m.idleSince[key] = now
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if now.Sub(since) >= maxIdle {
		delete(m.idleSince, key)
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "idle-connection-dos",
			Action:      domain.ActionBanForDisconnect,
			Duration:    m.duration,
			Description: fmt.Sprintf("Peer remained idle (<%d B/s) for %s", minSpeed, now.Sub(since).Truncate(time.Second)),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// AntiVampire detects well-known Xunlei/vampire BitTorrent leecher signatures.
type AntiVampire struct {
	cfg      config.AntiVampireConfig
	duration time.Duration
}

var vampirePeerIDPrefixes = []string{
	"-xl0012", "-xl0018", "-xl0019",
	"-gt0002", "-gt0003",
	"-hp0001", "-dt0001", "-xm0001",
}

func NewAntiVampire(cfg config.AntiVampireConfig, fallback time.Duration) *AntiVampire {
	return &AntiVampire{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
	}
}

func (m *AntiVampire) Name() string  { return "AntiVampire" }
func (m *AntiVampire) Enabled() bool { return m.cfg.Enabled }

func (m *AntiVampire) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	pid := strings.ToLower(peer.PeerID)
	for _, prefix := range vampirePeerIDPrefixes {
		if strings.HasPrefix(pid, prefix) {
			return domain.CheckResult{
				ModuleName:  m.Name(),
				RuleName:    "anti-vampire:" + prefix,
				Action:      domain.ActionBan,
				Duration:    m.duration,
				Description: fmt.Sprintf("Detected known vampire PeerID signature %q", peer.PeerID),
			}
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}
