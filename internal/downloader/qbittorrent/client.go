package qbittorrent

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's qBittorrent and qBittorrent Enhanced Edition adapter.
type Client struct {
	cfg        config.DownloaderSettings
	endpoint   string
	httpClient *http.Client

	mu       sync.Mutex
	loggedIn bool
}

func New(cfg config.DownloaderSettings) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("qbittorrent endpoint is required")
	}
	jar, err := cookiejar.New(nil)
	if err != nil {
		return nil, err
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	transport := &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: !cfg.VerifySSL}, //nolint:gosec // user-controlled setting
	}
	return &Client{
		cfg:      cfg,
		endpoint: endpoint,
		httpClient: &http.Client{
			Jar:       jar,
			Timeout:   timeout,
			Transport: transport,
		},
	}, nil
}

func (c *Client) ID() string   { return c.cfg.ID }
func (c *Client) Name() string { return c.cfg.Name }
func (c *Client) Type() string { return c.cfg.Type }
func (c *Client) IgnorePrivate() bool {
	return c.cfg.IgnorePrivate
}
func (c *Client) Paused() bool {
	return c.cfg.Paused
}
func (c *Client) Features() domain.FeatureFlag {
	return domain.FlagReadPeerSpeed | domain.FlagLiveUpdateBTBanList | domain.FlagUnbanIP | domain.FlagTrafficStats | domain.FlagPrivateTorrent
}
func (c *Client) Close() error {
	c.httpClient.CloseIdleConnections()
	return nil
}

func (c *Client) Login(ctx context.Context) error {
	c.mu.Lock()
	defer c.mu.Unlock()

	// Fast check: try /api/v2/app/version first (supports IP-whitelisted / fakeqb instances without auth).
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint+"/api/v2/app/version", nil)
	if err != nil {
		return err
	}
	c.applyBasicAuth(req)
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return fmt.Errorf("qbittorrent version probe: %w", err)
	}
	_, _ = io.Copy(io.Discard, resp.Body)
	_ = resp.Body.Close()
	if resp.StatusCode == http.StatusOK {
		c.loggedIn = true
		return nil
	}

	form := url.Values{}
	form.Set("username", c.cfg.Username)
	form.Set("password", c.cfg.Password)
	loginReq, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint+"/api/v2/auth/login", strings.NewReader(form.Encode()))
	if err != nil {
		return err
	}
	loginReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	loginReq.Header.Set("Referer", c.endpoint)
	c.applyBasicAuth(loginReq)

	loginResp, err := c.httpClient.Do(loginReq)
	if err != nil {
		return fmt.Errorf("qbittorrent login: %w", err)
	}
	defer loginResp.Body.Close()
	body, _ := io.ReadAll(loginResp.Body)
	if loginResp.StatusCode != http.StatusOK || !strings.Contains(strings.ToLower(string(body)), "ok") {
		return fmt.Errorf("qbittorrent login failed (status=%d, body=%q)", loginResp.StatusCode, strings.TrimSpace(string(body)))
	}
	c.loggedIn = true
	return nil
}

type qbTorrentDTO struct {
	Hash         string  `json:"hash"`
	InfoHashV1   string  `json:"infohash_v1"`
	InfoHashV2   string  `json:"infohash_v2"`
	Name         string  `json:"name"`
	Size         int64   `json:"size"`
	TotalSize    int64   `json:"total_size"`
	Completed    int64   `json:"completed"`
	Progress     float64 `json:"progress"`
	UpSpeed      int64   `json:"upspeed"`
	DlSpeed      int64   `json:"dlspeed"`
	Private      bool    `json:"private"`
	SuperSeeding bool    `json:"super_seeding"`
	HasMetadata  bool    `json:"has_metadata"`
	State        string  `json:"state"`
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	body, err := c.doGet(ctx, "/api/v2/torrents/info?filter=active")
	if err != nil {
		return nil, err
	}
	var dtos []qbTorrentDTO
	if err := json.Unmarshal(body, &dtos); err != nil {
		return nil, fmt.Errorf("decode torrents/info: %w", err)
	}
	out := make([]domain.Torrent, 0, len(dtos))
	for _, d := range dtos {
		hash := d.Hash
		if hash == "" {
			hash = d.InfoHashV1
		}
		size := d.TotalSize
		if size <= 0 {
			size = d.Size
		}
		out = append(out, domain.Torrent{
			ID:            hash,
			Hash:          hash,
			Name:          d.Name,
			Size:          size,
			CompletedSize: d.Completed,
			Progress:      d.Progress,
			UploadSpeed:   d.UpSpeed,
			DownloadSpeed: d.DlSpeed,
			Private:       d.Private,
			SuperSeeding:  d.SuperSeeding,
			HasMetadata:   d.HasMetadata,
			State:         d.State,
		})
	}
	return out, nil
}

type qbPeersResp struct {
	Peers map[string]qbPeerDTO `json:"peers"`
}

type qbPeerDTO struct {
	IP         string  `json:"ip"`
	Port       uint16  `json:"port"`
	Client     string  `json:"client"`
	PeerID     string  `json:"peer_id_client"`
	Connection string  `json:"connection"`
	DlSpeed    int64   `json:"dl_speed"`
	Downloaded int64   `json:"downloaded"`
	UpSpeed    int64   `json:"up_speed"`
	Uploaded   int64   `json:"uploaded"`
	Progress   float64 `json:"progress"`
	Flags      string  `json:"flags"`
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	body, err := c.doGet(ctx, "/api/v2/sync/torrentPeers?hash="+url.QueryEscape(torrent.Hash))
	if err != nil {
		return nil, err
	}
	var resp qbPeersResp
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("decode sync/torrentPeers: %w", err)
	}
	out := make([]domain.Peer, 0, len(resp.Peers))
	for _, p := range resp.Peers {
		addr, ok := domain.ParsePeerAddr(p.IP)
		if !ok {
			// Ignore I2P / Tor / non-IP addresses per PBH spec.
			continue
		}
		out = append(out, domain.Peer{
			Address:       addr,
			Port:          p.Port,
			RawAddress:    p.IP,
			PeerID:        p.PeerID,
			ClientName:    p.Client,
			DownloadSpeed: p.DlSpeed,
			Downloaded:    p.Downloaded,
			UploadSpeed:   p.UpSpeed,
			Uploaded:      p.Uploaded,
			Progress:      p.Progress,
			Flags:         p.Flags,
			Handshaking:   p.DlSpeed == 0 && p.UpSpeed == 0 && p.Client == "" && p.PeerID == "",
		})
	}
	return out, nil
}

func (c *Client) SetBanList(ctx context.Context, full []netip.Prefix, added, removed []domain.BanMetadata) error {
	// Incremental ban optimization when only additions occurred and increment-ban is enabled.
	hasSubnet := false
	for _, pr := range full {
		if !pr.IsSingleIP() {
			hasSubnet = true
			break
		}
	}
	if c.cfg.IncrementBan && !hasSubnet && len(removed) == 0 && len(added) > 0 {
		peers := make([]string, 0, len(added))
		for _, meta := range added {
			if meta.Peer.EffectiveIP() == "" {
				continue
			}
			port := meta.Peer.EffectivePort()
			if port == 0 {
				port = 1
			}
			addr := meta.Peer.EffectiveIP()
			if strings.Contains(addr, ":") && !strings.HasPrefix(addr, "[") {
				addr = "[" + addr + "]"
			}
			peers = append(peers, fmt.Sprintf("%s:%d", addr, port))
		}
		if len(peers) > 0 {
			form := url.Values{}
			form.Set("peers", strings.Join(peers, "|"))
			endpoint := "/api/v2/transfer/banPeers"
			if c.useShadowBan() {
				endpoint = "/api/v2/transfer/shadowbanPeers"
			}
			if err := c.doPostForm(ctx, endpoint, form); err == nil {
				return nil
			}
		}
	}

	// Full ban list sync via app/setPreferences -> banned_IPs.
	lines := make([]string, 0, len(full)*2)
	for _, p := range full {
		if p.IsSingleIP() {
			addr := p.Addr().Unmap()
			lines = append(lines, addr.String())
			if addr.Is4() {
				b := addr.As4()
				lines = append(lines, fmt.Sprintf("::ffff:%x:%x", uint16(b[0])<<8|uint16(b[1]), uint16(b[2])<<8|uint16(b[3])))
			}
		} else {
			lines = append(lines, p.String())
		}
	}
	prefKey := "banned_IPs"
	if c.useShadowBan() {
		prefKey = "shadow_banned_IPs"
	}
	prefs, err := json.Marshal(map[string]any{
		prefKey: strings.Join(lines, "\n"),
	})
	if err != nil {
		return err
	}
	form := url.Values{}
	form.Set("json", string(prefs))
	return c.doPostForm(ctx, "/api/v2/app/setPreferences", form)
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	body, err := c.doGet(ctx, "/api/v2/sync/maindata")
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var payload struct {
		ServerState struct {
			AlltimeDL int64 `json:"alltime_dl"`
			AlltimeUL int64 `json:"alltime_ul"`
			DlSpeed   int64 `json:"dl_info_speed"`
			UpSpeed   int64 `json:"up_info_speed"`
		} `json:"server_state"`
	}
	if err := json.Unmarshal(body, &payload); err != nil {
		return domain.DownloaderStats{}, err
	}
	return domain.DownloaderStats{
		TotalDownloaded: payload.ServerState.AlltimeDL,
		TotalUploaded:   payload.ServerState.AlltimeUL,
		DownloadSpeed:   payload.ServerState.DlSpeed,
		UploadSpeed:     payload.ServerState.UpSpeed,
	}, nil
}

func (c *Client) doGet(ctx context.Context, path string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint+path, nil)
	if err != nil {
		return nil, err
	}
	c.applyBasicAuth(req)
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusForbidden {
		if err := c.Login(ctx); err != nil {
			return nil, err
		}
		return c.doGetOnce(ctx, path)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("qbittorrent GET %s: status %d", path, resp.StatusCode)
	}
	return io.ReadAll(resp.Body)
}

func (c *Client) doGetOnce(ctx context.Context, path string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint+path, nil)
	if err != nil {
		return nil, err
	}
	c.applyBasicAuth(req)
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("qbittorrent GET %s: status %d", path, resp.StatusCode)
	}
	return io.ReadAll(resp.Body)
}

func (c *Client) doPostForm(ctx context.Context, path string, form url.Values) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint+path, strings.NewReader(form.Encode()))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Referer", c.endpoint)
	c.applyBasicAuth(req)
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode == http.StatusForbidden {
		if err := c.Login(ctx); err != nil {
			return err
		}
		req2, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint+path, strings.NewReader(form.Encode()))
		if err != nil {
			return err
		}
		req2.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req2.Header.Set("Referer", c.endpoint)
		c.applyBasicAuth(req2)
		resp2, err := c.httpClient.Do(req2)
		if err != nil {
			return err
		}
		defer resp2.Body.Close()
		_, _ = io.Copy(io.Discard, resp2.Body)
		if resp2.StatusCode < 200 || resp2.StatusCode >= 300 {
			return fmt.Errorf("qbittorrent POST %s: status %d", path, resp2.StatusCode)
		}
		return nil
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("qbittorrent POST %s: status %d", path, resp.StatusCode)
	}
	return nil
}

func (c *Client) applyBasicAuth(req *http.Request) {
	if c.cfg.BasicAuthUser != "" {
		req.SetBasicAuth(c.cfg.BasicAuthUser, c.cfg.BasicAuthPass)
	}
}

func (c *Client) useShadowBan() bool {
	return c.cfg.UseShadowBan && strings.EqualFold(c.cfg.Type, "qbittorrentee")
}
