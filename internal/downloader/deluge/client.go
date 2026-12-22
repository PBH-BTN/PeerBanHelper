package deluge

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/netip"
	"strings"
	"sync/atomic"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's Deluge Web JSON-RPC adapter with peerbanhelperadapter plugin.
type Client struct {
	cfg        config.DownloaderSettings
	rpcURL     string
	httpClient *http.Client
	reqID      atomic.Int64
}

func New(cfg config.DownloaderSettings) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("deluge endpoint is required")
	}
	rpcURL := endpoint
	if !strings.HasSuffix(rpcURL, "/json") {
		rpcURL += "/json"
	}
	jar, err := cookiejar.New(nil)
	if err != nil {
		return nil, err
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	return &Client{
		cfg:    cfg,
		rpcURL: rpcURL,
		httpClient: &http.Client{
			Jar:     jar,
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
	raw, err := c.call(ctx, "auth.login", []any{c.cfg.Password})
	if err != nil {
		return err
	}
	var ok bool
	if err := json.Unmarshal(raw, &ok); err != nil || !ok {
		return fmt.Errorf("deluge auth.login rejected")
	}
	return nil
}

type delugeTorrent struct {
	Hash       string       `json:"hash"`
	Name       string       `json:"name"`
	TotalSize  int64        `json:"total_size"`
	Progress   float64      `json:"progress"`
	Private    bool         `json:"private"`
	UploadRate int64        `json:"upload_payload_rate"`
	DownRate   int64        `json:"download_payload_rate"`
	Peers      []delugePeer `json:"peers"`
}

type delugePeer struct {
	IP       string  `json:"ip"`
	Client   string  `json:"client"`
	PeerID   string  `json:"peer_id"`
	Progress float64 `json:"progress"`
	DownSpd  int64   `json:"down_speed"`
	UpSpd    int64   `json:"up_speed"`
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	raw, err := c.call(ctx, "peerbanhelperadapter.get_active_torrents_info", []any{})
	if err != nil {
		return nil, err
	}
	var m map[string]delugeTorrent
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, fmt.Errorf("decode deluge torrents: %w", err)
	}
	out := make([]domain.Torrent, 0, len(m))
	for hash, t := range m {
		if t.Hash == "" {
			t.Hash = hash
		}
		out = append(out, domain.Torrent{
			ID:            t.Hash,
			Hash:          t.Hash,
			Name:          t.Name,
			Size:          t.TotalSize,
			Progress:      t.Progress / 100.0,
			Private:       t.Private,
			UploadSpeed:   t.UploadRate,
			DownloadSpeed: t.DownRate,
			HasMetadata:   t.TotalSize > 0,
		})
	}
	return out, nil
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	raw, err := c.call(ctx, "peerbanhelperadapter.get_active_torrents_info", []any{})
	if err != nil {
		return nil, err
	}
	var m map[string]delugeTorrent
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, err
	}
	t, ok := m[torrent.Hash]
	if !ok {
		return nil, nil
	}
	out := make([]domain.Peer, 0, len(t.Peers))
	for _, p := range t.Peers {
		host, port := splitHostPortLoose(p.IP)
		addr, ok := domain.ParsePeerAddr(host)
		if !ok {
			continue
		}
		out = append(out, domain.Peer{
			Address:       addr,
			Port:          port,
			RawAddress:    p.IP,
			PeerID:        p.PeerID,
			ClientName:    p.Client,
			Progress:      p.Progress,
			DownloadSpeed: p.DownSpd,
			UploadSpeed:   p.UpSpd,
		})
	}
	return out, nil
}

func (c *Client) SetBanList(ctx context.Context, full []netip.Prefix, added, removed []domain.BanMetadata) error {
	if c.cfg.IncrementBan && len(added) > 0 && len(removed) == 0 {
		ips := make([]string, 0, len(added))
		for _, m := range added {
			if m.Peer.EffectiveIP() != "" {
				ips = append(ips, m.Peer.EffectiveIP())
			}
		}
		if len(ips) > 0 {
			_, err := c.call(ctx, "peerbanhelperadapter.ban_ips", []any{ips})
			return err
		}
	}
	if c.cfg.IncrementBan && len(removed) > 0 && len(added) == 0 {
		ips := make([]string, 0, len(removed))
		for _, m := range removed {
			if m.Peer.EffectiveIP() != "" {
				ips = append(ips, m.Peer.EffectiveIP())
			}
		}
		if len(ips) > 0 {
			_, err := c.call(ctx, "peerbanhelperadapter.unban_ips", []any{ips})
			return err
		}
	}
	all := make([]string, 0, len(full))
	for _, p := range full {
		if p.IsSingleIP() {
			all = append(all, p.Addr().String())
		} else {
			all = append(all, p.String())
		}
	}
	_, err := c.call(ctx, "peerbanhelperadapter.replace_blocklist", []any{all})
	return err
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	raw, err := c.call(ctx, "core.get_session_status", []any{[]string{
		"payload_download_rate", "payload_upload_rate", "total_download", "total_upload",
	}})
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var m map[string]float64
	if err := json.Unmarshal(raw, &m); err != nil {
		return domain.DownloaderStats{}, nil
	}
	return domain.DownloaderStats{
		DownloadSpeed: int64(m["payload_download_rate"]),
		UploadSpeed:   int64(m["payload_upload_rate"]),
		TotalDownloaded: int64(m["total_download"]),
		TotalUploaded:   int64(m["total_upload"]),
	}, nil
}

func (c *Client) call(ctx context.Context, method string, params []any) (json.RawMessage, error) {
	payload, err := json.Marshal(map[string]any{
		"id":     c.reqID.Add(1),
		"method": method,
		"params": params,
	})
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.rpcURL, bytes.NewReader(payload))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("deluge RPC %s: %w", method, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("deluge RPC %s: status %d", method, resp.StatusCode)
	}
	var rpcResp struct {
		Result json.RawMessage `json:"result"`
		Error  any             `json:"error"`
	}
	if err := json.Unmarshal(body, &rpcResp); err != nil {
		return nil, err
	}
	if rpcResp.Error != nil {
		return nil, fmt.Errorf("deluge RPC %s error: %v", method, rpcResp.Error)
	}
	return rpcResp.Result, nil
}

func splitHostPortLoose(raw string) (string, uint16) {
	if strings.HasPrefix(raw, "[") {
		if idx := strings.LastIndex(raw, "]:"); idx > 0 {
			var port uint16
			_, _ = fmt.Sscanf(raw[idx+2:], "%d", &port)
			return raw[1:idx], port
		}
		return strings.Trim(raw, "[]"), 0
	}
	if strings.Count(raw, ":") == 1 {
		idx := strings.Index(raw, ":")
		var port uint16
		_, _ = fmt.Sscanf(raw[idx+1:], "%d", &port)
		return raw[:idx], port
	}
	return raw, 0
}
