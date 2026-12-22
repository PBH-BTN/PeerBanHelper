package bitcomet

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's BitComet v2.18+ WebUI API adapter.
type Client struct {
	cfg        config.DownloaderSettings
	endpoint   string
	clientID   string
	httpClient *http.Client

	mu          sync.Mutex
	deviceToken string
}

func New(cfg config.DownloaderSettings) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("bitcomet endpoint is required")
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	cid := cfg.ID
	if cid == "" {
		cid = "peerbanhelper-go"
	}
	return &Client{
		cfg:      cfg,
		endpoint: endpoint,
		clientID: cid,
		httpClient: &http.Client{
			Timeout: timeout,
			Transport: &http.Transport{
				TLSClientConfig: &tls.Config{InsecureSkipVerify: !cfg.VerifySSL}, //nolint:gosec
			},
		},
	}, nil
}

func (c *Client) ID() string          { return c.cfg.ID }
func (c *Client) Name() string        { return c.cfg.Name }
func (c *Client) Type() string        { return c.cfg.Type }
func (c *Client) IgnorePrivate() bool { return c.cfg.IgnorePrivate }
func (c *Client) Paused() bool        { return c.cfg.Paused }
func (c *Client) Features() domain.FeatureFlag {
	return domain.FlagReadPeerSpeed | domain.FlagLiveUpdateBTBanList | domain.FlagUnbanIP | domain.FlagPrivateTorrent
}
func (c *Client) Close() error {
	c.httpClient.CloseIdleConnections()
	return nil
}

func (c *Client) Login(ctx context.Context) error {
	credJSON, err := json.Marshal(map[string]string{
		"username": c.cfg.Username,
		"password": c.cfg.Password,
	})
	if err != nil {
		return err
	}
	encrypted, err := EncryptCredential(string(credJSON), c.clientID)
	if err != nil {
		return fmt.Errorf("encrypt bitcomet credential: %w", err)
	}
	loginRaw, err := c.postJSONWithBearer(ctx, "/api/webui/login", map[string]any{
		"authentication": encrypted,
		"client_id":      c.clientID,
	}, "")
	if err != nil {
		return err
	}
	var loginResp struct {
		ErrorCode   string `json:"error_code"`
		InviteToken string `json:"invite_token"`
		Version     string `json:"version"`
	}
	if err := json.Unmarshal(loginRaw, &loginResp); err != nil {
		return fmt.Errorf("decode bitcomet login: %w", err)
	}
	if strings.EqualFold(loginResp.ErrorCode, "PASSWORD_ERROR") {
		return fmt.Errorf("bitcomet incorrect credentials: %s", loginResp.ErrorCode)
	}
	if loginResp.ErrorCode != "" && !strings.EqualFold(loginResp.ErrorCode, "ok") {
		return fmt.Errorf("bitcomet login error: %s", loginResp.ErrorCode)
	}
	if loginResp.Version != "" && !isSupportedBitCometVersion(loginResp.Version) {
		return fmt.Errorf("bitcomet version %s unsupported (expected 2.18..2.23)", loginResp.Version)
	}

	tokenRaw, err := c.postJSONWithBearer(ctx, "/api/device_token/get", map[string]any{
		"device_id":    c.clientID,
		"device_name":  "PeerBanHelper - BitComet Adapter",
		"invite_token": loginResp.InviteToken,
		"platform":     "webui",
	}, loginResp.InviteToken)
	if err != nil {
		return err
	}
	var tokenResp struct {
		ErrorCode   string `json:"error_code"`
		DeviceToken string `json:"device_token"`
	}
	if err := json.Unmarshal(tokenRaw, &tokenResp); err != nil {
		return fmt.Errorf("decode bitcomet device token: %w", err)
	}
	if tokenResp.ErrorCode != "" && !strings.EqualFold(tokenResp.ErrorCode, "ok") {
		return fmt.Errorf("bitcomet device token error: %s", tokenResp.ErrorCode)
	}
	c.mu.Lock()
	c.deviceToken = tokenResp.DeviceToken
	c.mu.Unlock()
	return nil
}

func isSupportedBitCometVersion(ver string) bool {
	parts := strings.Split(strings.TrimPrefix(strings.TrimSpace(ver), "v"), ".")
	if len(parts) < 2 {
		return true
	}
	maj, err1 := strconv.Atoi(parts[0])
	min, err2 := strconv.Atoi(parts[1])
	if err1 != nil || err2 != nil {
		return true
	}
	if maj != 2 {
		return false
	}
	return min >= 18 && min <= 23
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	raw, err := c.postJSON(ctx, "/api_v2/task_list/get", map[string]any{
		"state_group": "ACTIVE",
		"type":        "BT",
	}, true)
	if err != nil {
		return nil, err
	}
	var resp struct {
		Tasks []struct {
			TaskID       int64   `json:"task_id"`
			InfoHash     string  `json:"infohash"`
			TaskName     string  `json:"task_name"`
			TotalSize    int64   `json:"total_size"`
			Progress     float64 `json:"progress"`
			Private      bool    `json:"is_private"`
			UploadRate   int64   `json:"upload_rate"`
			DownloadRate int64   `json:"download_rate"`
		} `json:"tasks"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	out := make([]domain.Torrent, 0, len(resp.Tasks))
	for _, t := range resp.Tasks {
		out = append(out, domain.Torrent{
			ID:            fmt.Sprintf("%d", t.TaskID),
			Hash:          t.InfoHash,
			Name:          t.TaskName,
			Size:          t.TotalSize,
			Progress:      t.Progress,
			Private:       t.Private,
			UploadSpeed:   t.UploadRate,
			DownloadSpeed: t.DownloadRate,
			HasMetadata:   t.TotalSize > 0,
		})
	}
	return out, nil
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	var taskID int64
	_, _ = fmt.Sscanf(torrent.ID, "%d", &taskID)
	raw, err := c.postJSON(ctx, "/api/task/peers/get", map[string]any{
		"task_id": taskID,
		"groups":  []string{"peers_connected"},
	}, true)
	if err != nil {
		return nil, err
	}
	var resp struct {
		Peers []struct {
			IP         string  `json:"ip"`
			RemotePort uint16  `json:"remote_port"`
			PeerID     string  `json:"peer_id"`
			ClientType string  `json:"client_type"`
			Permille   float64 `json:"permillage"`
			DownSize   int64   `json:"down_size"`
			UpSize     int64   `json:"up_size"`
			DownRate   int64   `json:"down_rate"`
			UpRate     int64   `json:"up_rate"`
		} `json:"peers"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	out := make([]domain.Peer, 0, len(resp.Peers))
	for _, p := range resp.Peers {
		addr, ok := domain.ParsePeerAddr(p.IP)
		if !ok {
			continue
		}
		out = append(out, domain.Peer{
			Address:       addr,
			Port:          p.RemotePort,
			RawAddress:    p.IP,
			PeerID:        p.PeerID,
			ClientName:    p.ClientType,
			Progress:      p.Permille / 1000.0,
			Downloaded:    p.DownSize,
			Uploaded:      p.UpSize,
			DownloadSpeed: p.DownRate,
			UploadSpeed:   p.UpRate,
		})
	}
	return out, nil
}

func (c *Client) SetBanList(ctx context.Context, full []netip.Prefix, _, removed []domain.BanMetadata) error {
	if len(removed) > 0 {
		ips := make([]string, 0, len(removed))
		for _, m := range removed {
			if ip := strings.TrimSpace(m.Peer.EffectiveIP()); ip != "" {
				ips = append(ips, ip)
			}
		}
		if len(ips) > 0 {
			if _, err := c.postJSON(ctx, "/api/task/peers/unban_peers", map[string]any{
				"ip_list":     ips,
				"unban_range": "unban_peers_in_all_tasks",
			}, true); err != nil {
				return err
			}
		}
	}

	lines := make([]string, 0, len(full))
	for _, p := range full {
		if p.IsSingleIP() {
			lines = append(lines, p.Addr().String())
		} else {
			lines = append(lines, p.Masked().String())
		}
	}
	encoded := base64.StdEncoding.EncodeToString([]byte(strings.Join(lines, "\n")))
	_, err := c.postJSON(ctx, "/api/config/ipfilter/upload", map[string]any{
		"import_type":    "replace",
		"data_type":      "data_file",
		"content_base64": encoded,
	}, true)
	return err
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	raw, err := c.postJSON(ctx, "/api/statistics_list/get", map[string]any{}, true)
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var resp struct {
		Statistics struct {
			DownloadRate  int64 `json:"download_rate"`
			UploadRate    int64 `json:"upload_rate"`
			TotalDownload int64 `json:"total_download"`
			TotalUpload   int64 `json:"total_upload"`
		} `json:"statistics"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return domain.DownloaderStats{}, nil
	}
	return domain.DownloaderStats{
		DownloadSpeed: resp.Statistics.DownloadRate,
		UploadSpeed:   resp.Statistics.UploadRate,
		TotalDownloaded: resp.Statistics.TotalDownload,
		TotalUploaded:   resp.Statistics.TotalUpload,
	}, nil
}

func (c *Client) postJSON(ctx context.Context, path string, payload map[string]any, withAuth bool) ([]byte, error) {
	tok := ""
	if withAuth {
		c.mu.Lock()
		tok = c.deviceToken
		c.mu.Unlock()
	}
	return c.postJSONWithBearer(ctx, path, payload, tok)
}

func (c *Client) postJSONWithBearer(ctx context.Context, path string, payload map[string]any, bearer string) ([]byte, error) {
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint+path, bytes.NewReader(bodyBytes))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("bitcomet POST %s: %w", path, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("bitcomet POST %s: status %d", path, resp.StatusCode)
	}
	return raw, nil
}

func prefixBounds(p netip.Prefix) (string, string) {
	p = p.Masked()
	start := p.Addr()
	if p.IsSingleIP() {
		return start.String(), start.String()
	}
	if start.Is4() {
		b := start.As4()
		hostBits := 32 - p.Bits()
		var mask uint32
		if hostBits >= 32 {
			mask = ^uint32(0)
		} else {
			mask = (uint32(1) << hostBits) - 1
		}
		v := (uint32(b[0])<<24 | uint32(b[1])<<16 | uint32(b[2])<<8 | uint32(b[3])) | mask
		end := netip.AddrFrom4([4]byte{byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)})
		return start.String(), end.String()
	}
	b := start.As16()
	bits := p.Bits()
	for i := bits; i < 128; i++ {
		b[i/8] |= 1 << (7 - uint(i%8))
	}
	return start.String(), netip.AddrFrom16(b).String()
}
