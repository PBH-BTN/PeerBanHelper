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
	hunted  map[netip.Prefix]time.Time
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
		hunted:   make(map[netip.Prefix]time.Time),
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
	if peer.Address.Is4() && m.cfg.TolerateNumIPv4 > 0 {
		threshold = m.cfg.TolerateNumIPv4
	} else if peer.Address.Is6() && m.cfg.TolerateNumIPv6 > 0 {
		threshold = m.cfg.TolerateNumIPv6
	}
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

	if m.cfg.KeepHunting {
		if exp, ok := m.hunted[subnet]; ok {
			if now.Before(exp) {
				return domain.CheckResult{
					ModuleName:  m.Name(),
					RuleName:    fmt.Sprintf("multi-dial-hunting:%s", subnet),
					Action:      domain.ActionBan,
					Duration:    m.duration,
					Description: fmt.Sprintf("Subnet %s is under active multi-dial hunting", subnet),
				}
			}
			delete(m.hunted, subnet)
		}
	}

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
		if m.cfg.KeepHunting {
			huntSec := m.cfg.KeepHuntingTimeSec
			if huntSec <= 0 {
				huntSec = 3600
			}
			m.hunted[subnet] = now.Add(time.Duration(huntSec) * time.Second)
		}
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
		threshold = 1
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

// IdleConnectionDosProtection mirrors Java's IdleConnectionDosProtection.java.
// ProtectMode: 0 = DETERMINED_BY_PEER_FLAGS, 1 = ALWAYS_SEEDING, 2 = ALWAYS_SEEDING_AND_DOWNLOADING.
type IdleConnectionDosProtection struct {
	cfg      config.IdleConnectionDosProtectionConfig
	duration time.Duration

	mu              sync.Mutex
	idleConnections map[idleKey]*idleConnInfo
}

type idleKey struct {
	addr netip.Addr
	port uint16
}

type idleConnInfo struct {
	idleStartTime time.Time
	percentage    float64
	uploaded      int64
	downloaded    int64
	notHitCounter int
}

func NewIdleConnectionDosProtection(cfg config.IdleConnectionDosProtectionConfig, fallback time.Duration) *IdleConnectionDosProtection {
	return &IdleConnectionDosProtection{
		cfg:             cfg,
		duration:        config.ParseDurationOrDefault(cfg.BanDuration, fallback),
		idleConnections: make(map[idleKey]*idleConnInfo),
	}
}

func (m *IdleConnectionDosProtection) Name() string  { return "Idle Connection DoS Protection" }
func (m *IdleConnectionDosProtection) Enabled() bool { return m.cfg.Enabled }

func (m *IdleConnectionDosProtection) Check(_ context.Context, _ string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !peer.Address.IsValid() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	isSeeding := torrent.Progress >= 1.0
	switch m.cfg.ProtectMode {
	case 1: // ALWAYS_SEEDING
		if !isSeeding {
			return domain.CheckResult{Action: domain.ActionNoAction}
		}
	case 0: // DETERMINED_BY_PEER_FLAGS
		if !isSeeding {
			if peer.Flags == "" {
				return domain.CheckResult{Action: domain.ActionNoAction}
			}
			// d/D = local interested, u/U = remote interested
			if strings.ContainsAny(peer.Flags, "dDuU") {
				return domain.CheckResult{Action: domain.ActionNoAction}
			}
		}
	}

	speedThreshold := m.cfg.IdleSpeedThreshold
	if speedThreshold <= 0 && m.cfg.MinStatusChangeSpeedBytes > 0 {
		speedThreshold = m.cfg.MinStatusChangeSpeedBytes
	}
	if speedThreshold <= 0 {
		speedThreshold = 64
	}
	maxIdle := time.Duration(m.cfg.MaxAllowedIdleTimeMillis) * time.Millisecond
	if maxIdle <= 0 {
		maxIdle = 300 * time.Second
	}

	key := idleKey{addr: peer.Address.Unmap(), port: peer.Port}
	now := time.Now()

	m.mu.Lock()
	defer m.mu.Unlock()

	if peer.UploadSpeed > speedThreshold || peer.DownloadSpeed > speedThreshold {
		delete(m.idleConnections, key)
		return domain.CheckResult{Action: domain.ActionNoAction}
	}

	info, ok := m.idleConnections[key]
	if !ok {
		m.idleConnections[key] = &idleConnInfo{
			idleStartTime: now,
			percentage:    peer.Progress * 100.0,
			uploaded:      peer.Uploaded,
			downloaded:    peer.Downloaded,
		}
		return domain.CheckResult{Action: domain.ActionNoAction}
	}

	elapsedMs := now.Sub(info.idleStartTime).Milliseconds() + 1
	avgUp := (peer.Uploaded - info.uploaded) / elapsedMs
	avgDown := (peer.Downloaded - info.downloaded) / elapsedMs
	pctChange := peer.Progress*100.0 - info.percentage
	if pctChange < 0 {
		pctChange = -pctChange
	}

	if avgUp > speedThreshold || avgDown > speedThreshold {
		delete(m.idleConnections, key)
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if m.cfg.ResetOnStatusChange && m.cfg.MinStatusChangePercentage > 0 && pctChange >= m.cfg.MinStatusChangePercentage {
		delete(m.idleConnections, key)
		return domain.CheckResult{Action: domain.ActionNoAction}
	}

	if now.Sub(info.idleStartTime) > maxIdle {
		delete(m.idleConnections, key)
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "idle-connection-dos",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Peer %s:%d remained idle for %s", key.addr, key.port, now.Sub(info.idleStartTime).Truncate(time.Millisecond)),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

// OnPeersRetrieved mirrors Java BatchMonitorFeatureModule.onPeersRetrieved cleanup (>5 misses).
func (m *IdleConnectionDosProtection) OnPeersRetrieved(peers []domain.Peer) {
	seen := make(map[idleKey]struct{}, len(peers))
	for _, p := range peers {
		if p.Address.IsValid() {
			seen[idleKey{addr: p.Address.Unmap(), port: p.Port}] = struct{}{}
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for k, info := range m.idleConnections {
		if _, ok := seen[k]; !ok {
			info.notHitCounter++
			if info.notHitCounter > 5 {
				delete(m.idleConnections, k)
			}
		}
	}
}

// AntiVampire mirrors Java's AntiVampire.java Xunlei preset strategy:
// - Non-0019/0020 Xunlei clients are always banned.
// - Xunlei 0019/0020 clients are allowed while downloading, but banned when the torrent is seeding.
type AntiVampire struct {
	cfg      config.AntiVampireConfig
	duration time.Duration
}

func NewAntiVampire(cfg config.AntiVampireConfig, fallback time.Duration) *AntiVampire {
	return &AntiVampire{
		cfg:      cfg,
		duration: config.ParseDurationOrDefault(cfg.BanDuration, fallback),
	}
}

func (m *AntiVampire) Name() string  { return "Anti Vampire" }
func (m *AntiVampire) Enabled() bool { return m.cfg.Enabled }

func (m *AntiVampire) Check(_ context.Context, _ string, torrent domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !m.cfg.Enabled || !m.cfg.Presets.Xunlei.Enabled {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	isXunlei := false
	isPost0019 := false
	if peer.PeerID != "" {
		pid := strings.ToLower(peer.PeerID)
		if strings.HasPrefix(pid, "-xl") {
			isXunlei = true
			if strings.HasPrefix(pid, "-xl0019") || strings.HasPrefix(pid, "-xl0020") {
				isPost0019 = true
			}
		}
	}
	if peer.ClientName != "" {
		cn := strings.ToLower(peer.ClientName)
		if strings.HasPrefix(cn, "xunlei") {
			isXunlei = true
			if strings.Contains(cn, "0019") || strings.Contains(cn, "0.0.1.9") ||
				strings.Contains(cn, "0020") || strings.Contains(cn, "0.0.2.0") {
				isPost0019 = true
			}
		}
	}
	if !isXunlei {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if !isPost0019 {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "anti-vampire:xunlei-non-0019",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Banned non-0019/0020 Xunlei client (%s / %s)", peer.PeerID, peer.ClientName),
		}
	}
	if torrent.Progress >= 1.0 {
		return domain.CheckResult{
			ModuleName:  m.Name(),
			RuleName:    "anti-vampire:xunlei-0019-seeding",
			Action:      domain.ActionBan,
			Duration:    m.duration,
			Description: fmt.Sprintf("Banned Xunlei 0019/0020 on seeding torrent (%s / %s)", peer.PeerID, peer.ClientName),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}
