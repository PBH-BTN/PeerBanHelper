package transmission

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's Transmission RPC adapter.
type Client struct {
	cfg        config.DownloaderSettings
	rpcURL     string
	blockURL   string
	httpClient *http.Client

	mu        sync.Mutex
	sessionID string
}

func New(cfg config.DownloaderSettings, blocklistURL string) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("transmission endpoint is required")
	}
	rpcPath := cfg.RPCURL
	if rpcPath == "" {
		rpcPath = "/transmission/rpc"
	}
	if !strings.HasPrefix(rpcPath, "/") {
		rpcPath = "/" + rpcPath
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	return &Client{
		cfg:      cfg,
		rpcURL:   endpoint + rpcPath,
		blockURL: blocklistURL,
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
	return domain.FlagReadPeerSpeed | domain.FlagTrafficStats | domain.FlagPrivateTorrent
}
func (c *Client) Close() error {
	c.httpClient.CloseIdleConnections()
	return nil
}

type rpcRequest struct {
	Method    string         `json:"method"`
	Arguments map[string]any `json:"arguments,omitempty"`
}

type rpcResponse struct {
	Result    string          `json:"result"`
	Arguments json.RawMessage `json:"arguments"`
}

func (c *Client) Login(ctx context.Context) error {
	_, err := c.call(ctx, "session-get", map[string]any{"fields": []string{"version", "rpc-version"}})
	return err
}

type trTorrent struct {
	ID              int64    `json:"id"`
	HashString      string   `json:"hashString"`
	Name            string   `json:"name"`
	TotalSize       int64    `json:"totalSize"`
	HaveValid       int64    `json:"haveValid"`
	PercentDone     float64  `json:"percentDone"`
	RateUpload      int64    `json:"rateUpload"`
	RateDownload    int64    `json:"rateDownload"`
	IsPrivate       bool     `json:"isPrivate"`
	Status          int      `json:"status"`
	Peers           []trPeer `json:"peers"`
}

type trPeer struct {
	Address    string  `json:"address"`
	Port       uint16  `json:"port"`
	ClientName string  `json:"clientName"`
	Progress   float64 `json:"progress"`
	RateToPeer int64   `json:"rateToPeer"`
	RateToCli  int64   `json:"rateToClient"`
	FlagStr    string  `json:"flagStr"`
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	raw, err := c.call(ctx, "torrent-get", map[string]any{
		"fields": []string{"id", "hashString", "name", "totalSize", "haveValid", "percentDone", "rateUpload", "rateDownload", "isPrivate", "status"},
	})
	if err != nil {
		return nil, err
	}
	var payload struct {
		Torrents []trTorrent `json:"torrents"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return nil, err
	}
	out := make([]domain.Torrent, 0, len(payload.Torrents))
	for _, t := range payload.Torrents {
		if t.Status == 0 { // stopped
			continue
		}
		out = append(out, domain.Torrent{
			ID:            fmt.Sprintf("%d", t.ID),
			Hash:          t.HashString,
			Name:          t.Name,
			Size:          t.TotalSize,
			CompletedSize: t.HaveValid,
			Progress:      t.PercentDone,
			UploadSpeed:   t.RateUpload,
			DownloadSpeed: t.RateDownload,
			Private:       t.IsPrivate,
			HasMetadata:   t.TotalSize > 0,
		})
	}
	return out, nil
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	raw, err := c.call(ctx, "torrent-get", map[string]any{
		"ids":    []string{torrent.Hash},
		"fields": []string{"peers"},
	})
	if err != nil {
		return nil, err
	}
	var payload struct {
		Torrents []trTorrent `json:"torrents"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return nil, err
	}
	if len(payload.Torrents) == 0 {
		return nil, nil
	}
	peers := payload.Torrents[0].Peers
	out := make([]domain.Peer, 0, len(peers))
	for _, p := range peers {
		addr, ok := domain.ParsePeerAddr(p.Address)
		if !ok {
			continue
		}
		out = append(out, domain.Peer{
			Address:       addr,
			Port:          p.Port,
			RawAddress:    p.Address,
			ClientName:    p.ClientName,
			UploadSpeed:   p.RateToPeer,
			DownloadSpeed: p.RateToCli,
			Progress:      p.Progress,
			Flags:         p.FlagStr,
		})
	}
	return out, nil
}

func (c *Client) SetBanList(ctx context.Context, _ []netip.Prefix, _, _ []domain.BanMetadata) error {
	if c.blockURL == "" {
		return nil
	}
	sep := "?"
	if strings.Contains(c.blockURL, "?") {
		sep = "&"
	}
	blockURL := fmt.Sprintf("%s%st=%d", c.blockURL, sep, time.Now().UnixMilli())
	if _, err := c.call(ctx, "session-set", map[string]any{
		"blocklist-enabled": true,
		"blocklist-url":     blockURL,
	}); err != nil {
		return err
	}
	_, err := c.call(ctx, "blocklist-update", nil)
	return err
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	raw, err := c.call(ctx, "session-stats", nil)
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var payload struct {
		DownloadSpeed   int64 `json:"downloadSpeed"`
		UploadSpeed     int64 `json:"uploadSpeed"`
		CumulativeStats struct {
			UploadedBytes   int64 `json:"uploadedBytes"`
			DownloadedBytes int64 `json:"downloadedBytes"`
		} `json:"cumulative-stats"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return domain.DownloaderStats{}, err
	}
	return domain.DownloaderStats{
		TotalUploaded:   payload.CumulativeStats.UploadedBytes,
		TotalDownloaded: payload.CumulativeStats.DownloadedBytes,
		UploadSpeed:     payload.UploadSpeed,
		DownloadSpeed:   payload.DownloadSpeed,
	}, nil
}

func (c *Client) call(ctx context.Context, method string, args map[string]any) (json.RawMessage, error) {
	bodyBytes, err := json.Marshal(rpcRequest{Method: method, Arguments: args})
	if err != nil {
		return nil, err
	}

	for attempt := 0; attempt < 2; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.rpcURL, bytes.NewReader(bodyBytes))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/json")
		user, pass := c.cfg.BasicAuthUser, c.cfg.BasicAuthPass
		if user == "" {
			user, pass = c.cfg.Username, c.cfg.Password
		}
		if user != "" {
			req.SetBasicAuth(user, pass)
		}
		c.mu.Lock()
		sid := c.sessionID
		c.mu.Unlock()
		if sid != "" {
			req.Header.Set("X-Transmission-Session-Id", sid)
		}

		resp, err := c.httpClient.Do(req)
		if err != nil {
			return nil, fmt.Errorf("transmission RPC %s: %w", method, err)
		}
		respBytes, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()

		if resp.StatusCode == http.StatusConflict {
			if newSID := resp.Header.Get("X-Transmission-Session-Id"); newSID != "" {
				c.mu.Lock()
				c.sessionID = newSID
				c.mu.Unlock()
				continue
			}
		}
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			return nil, fmt.Errorf("transmission RPC %s: status %d", method, resp.StatusCode)
		}
		var rpcResp rpcResponse
		if err := json.Unmarshal(respBytes, &rpcResp); err != nil {
			return nil, fmt.Errorf("decode transmission RPC %s: %w", method, err)
		}
		if rpcResp.Result != "success" {
			return nil, fmt.Errorf("transmission RPC %s failed: %s", method, rpcResp.Result)
		}
		return rpcResp.Arguments, nil
	}
	return nil, fmt.Errorf("transmission RPC %s: session handshake failed", method)
}
