package banpipeline

import (
	"context"
	"fmt"
	"log/slog"
	"net/netip"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sync/errgroup"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

// BanList manages active banned IP prefixes in memory with thread safety.
type BanList struct {
	mu   sync.RWMutex
	bans map[netip.Prefix]domain.BanMetadata
}

func NewBanList() *BanList {
	return &BanList{bans: make(map[netip.Prefix]domain.BanMetadata)}
}

func (b *BanList) Load(initial map[netip.Prefix]domain.BanMetadata) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.bans = make(map[netip.Prefix]domain.BanMetadata, len(initial))
	for k, v := range initial {
		b.bans[k] = v
	}
}

func (b *BanList) Add(prefix netip.Prefix, meta domain.BanMetadata) (added bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	_, exists := b.bans[prefix]
	b.bans[prefix] = meta
	return !exists
}

func (b *BanList) Remove(prefix netip.Prefix) (domain.BanMetadata, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	meta, ok := b.bans[prefix]
	if ok {
		delete(b.bans, prefix)
	}
	return meta, ok
}

func (b *BanList) Contains(addr netip.Addr) bool {
	b.mu.RLock()
	defer b.mu.RUnlock()
	single := netip.PrefixFrom(addr.Unmap(), addr.Unmap().BitLen())
	if _, ok := b.bans[single]; ok {
		return true
	}
	for p := range b.bans {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

func (b *BanList) RemoveExpired(now time.Time) []domain.BanMetadata {
	b.mu.Lock()
	defer b.mu.Unlock()
	var expired []domain.BanMetadata
	for prefix, meta := range b.bans {
		if !meta.UnbanAt.IsZero() && !meta.UnbanAt.Time().After(now) {
			expired = append(expired, meta)
			delete(b.bans, prefix)
		}
	}
	return expired
}

func (b *BanList) Snapshot() (map[netip.Prefix]domain.BanMetadata, []netip.Prefix) {
	b.mu.RLock()
	defer b.mu.RUnlock()
	copied := make(map[netip.Prefix]domain.BanMetadata, len(b.bans))
	prefixes := make([]netip.Prefix, 0, len(b.bans))
	for p, m := range b.bans {
		copied[p] = m
		prefixes = append(prefixes, p)
	}
	sort.Slice(prefixes, func(i, j int) bool {
		return prefixes[i].String() < prefixes[j].String()
	})
	return copied, prefixes
}

func (b *BanList) Len() int {
	b.mu.RLock()
	defer b.mu.RUnlock()
	return len(b.bans)
}

// Engine coordinates BanWave scheduling, DigestionSession execution, and ban synchronization.
type Engine struct {
	mu          sync.RWMutex
	logger      *slog.Logger
	dlManager   *downloader.Manager
	store       *storage.Store
	banList     *BanList
	rules       []rule.RuleModule
	ignoreCIDRs []netip.Prefix
	profile     *config.ProfileConfig
	persistBans bool
	onLog       func(level, msg string)

	waveCount      atomic.Int64
	checkCount     atomic.Int64
	sessionBans    atomic.Int64
	sessionUnbans  atomic.Int64
	lastWaveMillis atomic.Int64
	wastedTraffic  atomic.Int64
	globalPaused   atomic.Bool

	onPeersRetrieved func(ctx context.Context, dlID string, t domain.Torrent, peers []domain.Peer)
	onBansAdded      func(ctx context.Context, added []domain.BanMetadata)
	onTrafficSample  func(ctx context.Context, dlID string, uploaded, downloaded int64)
}

type EngineMetrics struct {
	BanWaves       int64 `json:"banWaves"`
	PeersChecked   int64 `json:"peersChecked"`
	SessionBans    int64 `json:"sessionBans"`
	SessionUnbans  int64 `json:"sessionUnbans"`
	ActiveBans     int   `json:"activeBans"`
	LastWaveMillis int64 `json:"lastWaveMillis"`
	WastedTraffic  int64 `json:"wastedTraffic"`
}

func NewEngine(
	logger *slog.Logger,
	dlManager *downloader.Manager,
	store *storage.Store,
	profile *config.ProfileConfig,
	rules []rule.RuleModule,
	persistBans bool,
	onLog func(level, msg string),
) *Engine {
	var ignore []netip.Prefix
	for _, raw := range profile.IgnorePeersFromAddresses {
		if p, err := netip.ParsePrefix(strings.TrimSpace(raw)); err == nil {
			ignore = append(ignore, p.Masked())
		} else if a, err := netip.ParseAddr(strings.TrimSpace(raw)); err == nil {
			a = a.Unmap()
			ignore = append(ignore, netip.PrefixFrom(a, a.BitLen()))
		}
	}
	return &Engine{
		logger:      logger,
		dlManager:   dlManager,
		store:       store,
		banList:     NewBanList(),
		rules:       rules,
		ignoreCIDRs: ignore,
		profile:     profile,
		persistBans: persistBans,
		onLog:       onLog,
	}
}

func (e *Engine) BanList() *BanList {
	return e.banList
}

func (e *Engine) Paused() bool      { return e.globalPaused.Load() }
func (e *Engine) SetPaused(v bool)  { e.globalPaused.Store(v) }

func (e *Engine) SetHooks(
	onPeers func(ctx context.Context, dlID string, t domain.Torrent, peers []domain.Peer),
	onBans func(ctx context.Context, added []domain.BanMetadata),
	onTraffic func(ctx context.Context, dlID string, uploaded, downloaded int64),
) {
	e.onPeersRetrieved = onPeers
	e.onBansAdded = onBans
	e.onTrafficSample = onTraffic
}

func (e *Engine) Metrics() EngineMetrics {
	return EngineMetrics{
		BanWaves:       e.waveCount.Load(),
		PeersChecked:   e.checkCount.Load(),
		SessionBans:    e.sessionBans.Load(),
		SessionUnbans:  e.sessionUnbans.Load(),
		ActiveBans:     e.banList.Len(),
		LastWaveMillis: e.lastWaveMillis.Load(),
		WastedTraffic:  e.wastedTraffic.Load(),
	}
}

func (e *Engine) LoadPersistedBans(ctx context.Context) error {
	if !e.persistBans || e.store == nil {
		return nil
	}
	loaded, err := e.store.LoadBanList(ctx, time.Now())
	if err != nil {
		return err
	}
	filtered := make(map[netip.Prefix]domain.BanMetadata, len(loaded))
	for p, m := range loaded {
		if e.isIgnored(p.Addr()) {
			continue
		}
		filtered[p] = m
	}
	e.banList.Load(filtered)
	e.emitLog("INFO", fmt.Sprintf("Loaded %d persisted active bans", len(filtered)))
	return nil
}

func (e *Engine) Run(ctx context.Context) {
	interval := e.profile.CheckInterval()
	ticker := time.NewTicker(interval)
	defer ticker.Stop()

	e.RunBanWave(ctx)

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			e.RunBanWave(ctx)
		}
	}
}

type downloaderSnapshot struct {
	dl       downloader.Downloader
	torrents []domain.Torrent
	peers    map[string][]domain.Peer
}

func (e *Engine) RunBanWave(ctx context.Context) {
	if e.globalPaused.Load() {
		return
	}
	start := time.Now()
	now := start

	removed := e.banList.RemoveExpired(now)
	if len(removed) > 0 {
		e.sessionUnbans.Add(int64(len(removed)))
	}

	dls := e.dlManager.All()
	var (
		snapMu    sync.Mutex
		snapshots []downloaderSnapshot
	)

	g, gctx := errgroup.WithContext(ctx)
	for _, dl := range dls {
		dl := dl
		if dl.Paused() {
			e.dlManager.UpdateStatus(dl.ID(), "PAUSED", "Paused by user", 0, 0, false)
			continue
		}
		g.Go(func() error {
			dlCtx, cancel := context.WithTimeout(gctx, 20*time.Second)
			defer cancel()

			if err := dl.Login(dlCtx); err != nil {
				e.dlManager.UpdateStatus(dl.ID(), "ERROR", err.Error(), 0, 0, false)
				e.emitLog("WARN", fmt.Sprintf("Downloader %s login failed: %v", dl.Name(), err))
				return nil
			}
			torrents, err := dl.ListTorrents(dlCtx)
			if err != nil {
				e.dlManager.UpdateStatus(dl.ID(), "ERROR", err.Error(), 0, 0, false)
				e.emitLog("WARN", fmt.Sprintf("Downloader %s list torrents failed: %v", dl.Name(), err))
				return nil
			}

			peerMap := make(map[string][]domain.Peer, len(torrents))
			totalPeers := 0
			for _, t := range torrents {
				if t.Private && dl.IgnorePrivate() {
					continue
				}
				peers, err := dl.ListPeers(dlCtx, t)
				if err != nil {
					continue
				}
				peerMap[t.Hash] = peers
				totalPeers += len(peers)
			}

			if e.onTrafficSample != nil {
				if st, err := dl.Stats(dlCtx); err == nil {
					e.onTrafficSample(dlCtx, dl.ID(), st.TotalUploaded, st.TotalDownloaded)
				}
			}
			e.dlManager.UpdateStatus(dl.ID(), "HEALTHY", "OK", len(torrents), totalPeers, false)
			snapMu.Lock()
			snapshots = append(snapshots, downloaderSnapshot{dl: dl, torrents: torrents, peers: peerMap})
			snapMu.Unlock()
			return nil
		})
	}
	_ = g.Wait()

	e.mu.RLock()
	activeRules := append([]rule.RuleModule(nil), e.rules...)
	globalBanDur := e.profile.GlobalBanDuration()
	e.mu.RUnlock()

	var added []domain.BanMetadata
	for _, snap := range snapshots {
		for _, t := range snap.torrents {
			peers := snap.peers[t.Hash]
			if e.onPeersRetrieved != nil && len(peers) > 0 {
				e.onPeersRetrieved(ctx, snap.dl.ID(), t, peers)
			}
			for _, r := range activeRules {
				if obs, ok := r.(interface{ OnPeersRetrieved([]domain.Peer) }); ok {
					obs.OnPeersRetrieved(peers)
				}
			}
			for _, p := range peers {
				e.checkCount.Add(1)
				if !p.Address.IsValid() || e.isIgnored(p.Address) || e.banList.Contains(p.Address) {
					continue
				}
				res := e.evaluateRulesWith(ctx, activeRules, snap.dl.ID(), t, p)
				if res.Action != domain.ActionBan && res.Action != domain.ActionBanForDisconnect {
					continue
				}
				dur := res.Duration
				if dur <= 0 {
					dur = globalBanDur
				}
				prefix := netip.PrefixFrom(p.Address.Unmap(), p.Address.Unmap().BitLen())
				meta := domain.BanMetadata{
					Context: res.ModuleName,
					Downloader: domain.DownloaderRef{
						ID:   snap.dl.ID(),
						Name: snap.dl.Name(),
						Type: snap.dl.Type(),
					},
					BanAt:            domain.EpochMillis(now),
					UnbanAt:          domain.EpochMillis(now.Add(dur)),
					BanForDisconnect: res.Action == domain.ActionBanForDisconnect,
					Torrent: domain.TorrentSummary{
						ID:       t.ID,
						Hash:     t.Hash,
						Name:     t.Name,
						Size:     t.Size,
						Progress: t.Progress,
						Private:  t.Private,
					},
					Peer: domain.PeerSummary{
						Address: domain.PeerAddressRef{
							IP:   p.Address.String(),
							Port: p.Port,
						},
						Port:          p.Port,
						PeerID:        p.PeerID,
						ClientName:    p.ClientName,
						Downloaded:    p.Downloaded,
						Uploaded:      p.Uploaded,
						DownloadSpeed: p.DownloadSpeed,
						UploadSpeed:   p.UploadSpeed,
						Progress:      p.Progress,
						Flags:         p.Flags,
					},
					RuleName:       domain.FlexText(res.RuleName),
					Description:    domain.FlexText(res.Description),
					StructuredData: res.StructuredData,
				}
				if e.banList.Add(prefix, meta) {
					added = append(added, meta)
					e.sessionBans.Add(1)
			if p.Uploaded > 0 {
						e.wastedTraffic.Add(p.Uploaded)
					}
					if e.store != nil {
						if err := e.store.RecordBanHistory(ctx, meta); err != nil {
							e.logger.Warn("failed to record ban history", "err", err)
						}
					}
					e.emitLog("INFO", fmt.Sprintf("[BAN] %s:%d (%s) on %s via %s (%s)",
						meta.Peer.EffectiveIP(), meta.Peer.EffectivePort(), meta.Peer.ClientName, snap.dl.Name(), meta.Context, meta.RuleName))
				}
			}
		}
	}

	if len(added) > 0 && e.onBansAdded != nil {
		e.onBansAdded(ctx, added)
	}
	banChanged := len(added) > 0 || len(removed) > 0
	fullMap, fullPrefixes := e.banList.Snapshot()
	if banChanged && e.persistBans && e.store != nil {
		if err := e.store.SaveBanList(ctx, fullMap); err != nil {
			e.logger.Warn("failed to persist banlist", "err", err)
		}
	}

	syncGroup, syncCtx := errgroup.WithContext(ctx)
	for _, snap := range snapshots {
		dl := snap.dl
		needsFull := e.dlManager.ConsumeNeedsFullSync(dl.ID())
		if !banChanged && !needsFull {
			continue
		}
		syncGroup.Go(func() error {
			sctx, cancel := context.WithTimeout(syncCtx, 15*time.Second)
			defer cancel()
			syncAdded := added
			syncRemoved := removed
			if needsFull {
				syncAdded = nil
				syncRemoved = []domain.BanMetadata{{}}
			}
			if err := dl.SetBanList(sctx, fullPrefixes, syncAdded, syncRemoved); err != nil {
				snapPeers := 0
				for _, pl := range snap.peers {
					snapPeers += len(pl)
				}
				e.dlManager.UpdateStatus(dl.ID(), "ERROR", "sync banlist: "+err.Error(), len(snap.torrents), snapPeers, true)
				e.emitLog("WARN", fmt.Sprintf("Failed to sync banlist to %s: %v", dl.Name(), err))
			}
			return nil
		})
	}
	_ = syncGroup.Wait()

	e.waveCount.Add(1)
	e.lastWaveMillis.Store(time.Since(start).Milliseconds())
}

func (e *Engine) ManualBan(ctx context.Context, rawAddr, reason string, duration time.Duration) error {
	prefix, err := parsePrefixOrAddr(rawAddr)
	if err != nil {
		return err
	}
	if duration <= 0 {
		e.mu.RLock()
		duration = e.profile.GlobalBanDuration()
		e.mu.RUnlock()
	}
	ipText := prefix.Addr().String()
	if prefix.Bits() != prefix.Addr().BitLen() {
		ipText = prefix.String()
	}
	now := time.Now()
	meta := domain.BanMetadata{
		Context:     "ManualBan",
		BanAt:       domain.EpochMillis(now),
		UnbanAt:     domain.EpochMillis(now.Add(duration)),
		RuleName:    "manual",
		Description: domain.FlexText(reason),
		Peer: domain.PeerSummary{
			Address: domain.PeerAddressRef{IP: ipText},
		},
	}
	e.banList.Add(prefix, meta)
	e.sessionBans.Add(1)
	if e.store != nil {
		_ = e.store.RecordBanHistory(ctx, meta)
		if e.persistBans {
			snap, _ := e.banList.Snapshot()
			_ = e.store.SaveBanList(ctx, snap)
		}
	}
	return e.SyncAll(ctx, []domain.BanMetadata{meta}, nil)
}

func (e *Engine) ManualUnban(ctx context.Context, rawAddr string) (bool, error) {
	prefix, err := parsePrefixOrAddr(rawAddr)
	if err != nil {
		return false, err
	}
	meta, ok := e.banList.Remove(prefix)
	if !ok {
		return false, nil
	}
	e.sessionUnbans.Add(1)
	return true, e.SyncAll(ctx, nil, []domain.BanMetadata{meta})
}

func (e *Engine) SyncAll(ctx context.Context, added, removed []domain.BanMetadata) error {
	fullMap, fullPrefixes := e.banList.Snapshot()
	if e.persistBans && e.store != nil {
		if err := e.store.SaveBanList(ctx, fullMap); err != nil {
			return err
		}
	}
	for _, dl := range e.dlManager.All() {
		if dl.Paused() {
			continue
		}
		_ = dl.SetBanList(ctx, fullPrefixes, added, removed)
	}
	return nil
}

func (e *Engine) evaluateRules(ctx context.Context, downloaderID string, t domain.Torrent, p domain.Peer) domain.CheckResult {
	e.mu.RLock()
	rules := append([]rule.RuleModule(nil), e.rules...)
	e.mu.RUnlock()
	return e.evaluateRulesWith(ctx, rules, downloaderID, t, p)
}

func (e *Engine) evaluateRulesWith(ctx context.Context, rules []rule.RuleModule, downloaderID string, t domain.Torrent, p domain.Peer) domain.CheckResult {
	best := domain.CheckResult{Action: domain.ActionNoAction}
	for _, r := range rules {
		if !r.Enabled() {
			continue
		}
		res := r.Check(ctx, downloaderID, t, p)
		if res.Action == domain.ActionSkip {
			return res
		}
		if res.Action > best.Action {
			best = res
		}
	}
	return best
}

func (e *Engine) isIgnored(addr netip.Addr) bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	for _, p := range e.ignoreCIDRs {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

func (e *Engine) emitLog(level, msg string) {
	if e.onLog != nil {
		e.onLog(level, msg)
	}
}

func parsePrefixOrAddr(s string) (netip.Prefix, error) {
	s = strings.TrimSpace(s)
	if p, err := netip.ParsePrefix(s); err == nil {
		return p.Masked(), nil
	}
	a, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Prefix{}, fmt.Errorf("invalid IP or CIDR %q: %w", s, err)
	}
	a = a.Unmap()
	return netip.PrefixFrom(a, a.BitLen()), nil
}

// ReloadProfile hot-swaps the active ProfileConfig, ignore prefixes, and rule modules.
func (e *Engine) ReloadProfile(profile *config.ProfileConfig, rules []rule.RuleModule) {
	var ignores []netip.Prefix
	if profile != nil {
		for _, raw := range profile.IgnorePeersFromAddresses {
			if pr, err := netip.ParsePrefix(strings.TrimSpace(raw)); err == nil {
				ignores = append(ignores, pr.Masked())
			} else if a, err := netip.ParseAddr(strings.TrimSpace(raw)); err == nil {
				a = a.Unmap()
				ignores = append(ignores, netip.PrefixFrom(a, a.BitLen()))
			}
		}
	}
	e.mu.Lock()
	if profile != nil {
		e.profile = profile
		e.ignoreCIDRs = ignores
	}
	if rules != nil {
		e.rules = rules
	}
	e.mu.Unlock()
}
