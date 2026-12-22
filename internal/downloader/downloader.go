package downloader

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

// Downloader defines the contract implemented by every BitTorrent client adapter.
type Downloader interface {
	ID() string
	Name() string
	Type() string
	Features() domain.FeatureFlag
	IgnorePrivate() bool
	Paused() bool
	Login(ctx context.Context) error
	ListTorrents(ctx context.Context) ([]domain.Torrent, error)
	ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error)
	SetBanList(ctx context.Context, full []netip.Prefix, added, removed []domain.BanMetadata) error
	Stats(ctx context.Context) (domain.DownloaderStats, error)
	Close() error
}

// RuntimeStatus captures live health of a downloader instance for WebUI and recovery logic.
type RuntimeStatus struct {
	ID               string    `json:"id"`
	Name             string    `json:"name"`
	Type             string    `json:"type"`
	Endpoint         string    `json:"endpoint"`
	LastStatus       string    `json:"lastStatus"` // HEALTHY, ERROR, PAUSED, UNKNOWN
	LastStatusMsg    string    `json:"lastStatusMessage"`
	ActiveTorrents   int       `json:"activeTorrents"`
	ActivePeers      int       `json:"activePeers"`
	LastUpdatedAt    time.Time `json:"lastUpdatedAt"`
	NeedsFullBanSync bool      `json:"-"`
}

// Factory creates a Downloader from persisted settings.
type Factory func(cfg config.DownloaderSettings) (Downloader, error)

// Manager owns downloader lifecycle, registry, and status tracking.
type Manager struct {
	mu          sync.RWMutex
	factories   map[string]Factory
	downloaders map[string]Downloader
	configs     map[string]config.DownloaderSettings
	statuses    map[string]*RuntimeStatus
}

func NewManager() *Manager {
	return &Manager{
		factories:   make(map[string]Factory),
		downloaders: make(map[string]Downloader),
		configs:     make(map[string]config.DownloaderSettings),
		statuses:    make(map[string]*RuntimeStatus),
	}
}

func (m *Manager) RegisterFactory(typeName string, f Factory) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.factories[strings.ToLower(typeName)] = f
}

func (m *Manager) LoadFromConfig(items []config.DownloaderSettings) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	for _, old := range m.downloaders {
		_ = old.Close()
	}
	m.downloaders = make(map[string]Downloader)
	m.configs = make(map[string]config.DownloaderSettings)
	m.statuses = make(map[string]*RuntimeStatus)

	for _, item := range items {
		if err := m.addLocked(item); err != nil {
			return err
		}
	}
	return nil
}

func (m *Manager) Add(cfg config.DownloaderSettings) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.addLocked(cfg)
}

func (m *Manager) addLocked(cfg config.DownloaderSettings) error {
	if cfg.ID == "" {
		cfg.ID = cfg.Name
	}
	if cfg.Name == "" {
		cfg.Name = cfg.ID
	}
	f, ok := m.factories[strings.ToLower(cfg.Type)]
	if !ok {
		return fmt.Errorf("unsupported downloader type: %q", cfg.Type)
	}
	dl, err := f(cfg)
	if err != nil {
		return fmt.Errorf("init downloader %s (%s): %w", cfg.ID, cfg.Type, err)
	}
	if old, exists := m.downloaders[cfg.ID]; exists {
		_ = old.Close()
	}
	m.downloaders[cfg.ID] = dl
	m.configs[cfg.ID] = cfg
	status := "UNKNOWN"
	if cfg.Paused {
		status = "PAUSED"
	}
	m.statuses[cfg.ID] = &RuntimeStatus{
		ID:               cfg.ID,
		Name:             cfg.Name,
		Type:             cfg.Type,
		Endpoint:         cfg.Endpoint,
		LastStatus:       status,
		NeedsFullBanSync: true,
	}
	return nil
}

func (m *Manager) Remove(id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	dl, ok := m.downloaders[id]
	if !ok {
		return false
	}
	_ = dl.Close()
	delete(m.downloaders, id)
	delete(m.configs, id)
	delete(m.statuses, id)
	return true
}

func (m *Manager) Get(id string) (Downloader, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	dl, ok := m.downloaders[id]
	return dl, ok
}

func (m *Manager) All() []Downloader {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]Downloader, 0, len(m.downloaders))
	for _, dl := range m.downloaders {
		out = append(out, dl)
	}
	return out
}

func (m *Manager) Configs() []config.DownloaderSettings {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]config.DownloaderSettings, 0, len(m.configs))
	for _, cfg := range m.configs {
		out = append(out, cfg)
	}
	return out
}

func (m *Manager) UpdateStatus(id, status, msg string, torrents, peers int, markNeedsFullSync bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	st, ok := m.statuses[id]
	if !ok {
		return
	}
	if st.LastStatus == "ERROR" && status == "HEALTHY" {
		st.NeedsFullBanSync = true
	}
	if markNeedsFullSync {
		st.NeedsFullBanSync = true
	}
	st.LastStatus = status
	st.LastStatusMsg = msg
	st.ActiveTorrents = torrents
	st.ActivePeers = peers
	st.LastUpdatedAt = time.Now()
}

func (m *Manager) ConsumeNeedsFullSync(id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	st, ok := m.statuses[id]
	if !ok {
		return false
	}
	needed := st.NeedsFullBanSync
	st.NeedsFullBanSync = false
	return needed
}

func (m *Manager) Statuses() []RuntimeStatus {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]RuntimeStatus, 0, len(m.statuses))
	for _, st := range m.statuses {
		out = append(out, *st)
	}
	return out
}

func (m *Manager) Close() {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, dl := range m.downloaders {
		_ = dl.Close()
	}
}

// TestConfig instantiates a temporary downloader from cfg via registered factories and tests Login(ctx).
func (m *Manager) TestConfig(ctx context.Context, cfg config.DownloaderSettings) error {
	m.mu.RLock()
	factory, ok := m.factories[strings.ToLower(strings.TrimSpace(cfg.Type))]
	m.mu.RUnlock()
	if !ok {
		return fmt.Errorf("unsupported downloader type: %s", cfg.Type)
	}
	dl, err := factory(cfg)
	if err != nil {
		return err
	}
	defer dl.Close()
	return dl.Login(ctx)
}
