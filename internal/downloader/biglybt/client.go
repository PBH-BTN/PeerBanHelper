package biglybt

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
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's BiglyBT Adapter plugin client (/metadata, /v2/snapshot, /v2/bans).
type Client struct {
	cfg        config.DownloaderSettings
	endpoint   string
	token      string
	httpClient *http.Client
}

func New(cfg config.DownloaderSettings) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("biglybt endpoint is required")
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	token := cfg.Password
	if token == "" {
		token = cfg.Username
	}
	return &Client{
		cfg:      cfg,
		endpoint: endpoint,
		token:    token,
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
	_, err := c.do(ctx, http.MethodGet, "/metadata", nil)
	return err
}

type snapshotEntry struct {
	Torrent struct {
		ID       string  `json:"id"`
		InfoHash string  `json:"infoHash"`
		Name     string  `json:"name"`
		Size     int64   `json:"size"`
		Progress float64 `json:"progress"`
		Private  bool    `json:"private"`
	} `json:"torrent"`
	Peers []struct {
		IP         string  `json:"ip"`
		Port       uint16  `json:"port"`
		PeerID     string  `json:"peerId"`
		ClientName string  `json:"clientName"`
		Progress   float64 `json:"progress"`
		Downloaded int64   `json:"downloaded"`
		Uploaded   int64   `json:"uploaded"`
		DownSpeed  int64   `json:"downloadSpeed"`
		UpSpeed    int64   `json:"uploadSpeed"`
		Flags      string  `json:"flags"`
	} `json:"peers"`
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	entries, err := c.fetchSnapshot(ctx)
	if err != nil {
		return nil, err
	}
	out := make([]domain.Torrent, 0, len(entries))
	for _, e := range entries {
		hash := e.Torrent.InfoHash
		if hash == "" {
			hash = e.Torrent.ID
		}
		out = append(out, domain.Torrent{
			ID:          e.Torrent.ID,
			Hash:        hash,
			Name:        e.Torrent.Name,
			Size:        e.Torrent.Size,
			Progress:    e.Torrent.Progress,
			Private:     e.Torrent.Private,
			HasMetadata: e.Torrent.Size > 0,
		})
	}
	return out, nil
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	entries, err := c.fetchSnapshot(ctx)
	if err != nil {
		return nil, err
	}
	for _, e := range entries {
		if e.Torrent.InfoHash != torrent.Hash && e.Torrent.ID != torrent.ID {
			continue
		}
		out := make([]domain.Peer, 0, len(e.Peers))
		for _, p := range e.Peers {
			addr, ok := domain.ParsePeerAddr(p.IP)
			if !ok {
				continue
			}
			out = append(out, domain.Peer{
				Address:       addr,
				Port:          p.Port,
				RawAddress:    p.IP,
				PeerID:        p.PeerID,
				ClientName:    p.ClientName,
				Progress:      p.Progress,
				Downloaded:    p.Downloaded,
				Uploaded:      p.Uploaded,
				DownloadSpeed: p.DownSpeed,
				UploadSpeed:   p.UpSpeed,
				Flags:         p.Flags,
			})
		}
		return out, nil
	}
	return nil, nil
}

func (c *Client) SetBanList(ctx context.Context, full []netip.Prefix, added, removed []domain.BanMetadata) error {
	ips := make([]string, 0, len(full))
	for _, p := range full {
		if p.IsSingleIP() {
			ips = append(ips, p.Addr().String())
		} else {
			ips = append(ips, p.String())
		}
	}
	body, err := json.Marshal(map[string]any{"ips": ips})
	if err != nil {
		return err
	}
	_, err = c.do(ctx, http.MethodPut, "/v2/bans", body)
	return err
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	body, err := c.do(ctx, http.MethodGet, "/statistics", nil)
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var payload struct {
		OverallDataBytesSent     int64 `json:"overallDataBytesSent"`
		OverallDataBytesReceived int64 `json:"overallDataBytesReceived"`
		DataSendRate             int64 `json:"dataSendRate"`
		DataReceiveRate          int64 `json:"dataReceiveRate"`
	}
	if err := json.Unmarshal(body, &payload); err != nil {
		return domain.DownloaderStats{}, nil
	}
	return domain.DownloaderStats{
		TotalUploaded:   payload.OverallDataBytesSent,
		TotalDownloaded: payload.OverallDataBytesReceived,
		UploadSpeed:   payload.DataSendRate,
		DownloadSpeed: payload.DataReceiveRate,
	}, nil
}

func (c *Client) fetchSnapshot(ctx context.Context) ([]snapshotEntry, error) {
	path := fmt.Sprintf("/v2/snapshot?includePrivate=%t", !c.cfg.IgnorePrivate)
	raw, err := c.do(ctx, http.MethodGet, path, nil)
	if err != nil {
		return nil, err
	}
	var entries []snapshotEntry
	if err := json.Unmarshal(raw, &entries); err != nil {
		return nil, fmt.Errorf("decode biglybt snapshot: %w", err)
	}
	return entries, nil
}

func (c *Client) do(ctx context.Context, method, path string, payload []byte) ([]byte, error) {
	var body io.Reader
	if payload != nil {
		body = bytes.NewReader(payload)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.endpoint+path, body)
	if err != nil {
		return nil, err
	}
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.token != "" {
		req.Header.Set("Authorization", "Bearer "+c.token)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("biglybt %s %s: %w", method, path, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("biglybt %s %s: status %d", method, path, resp.StatusCode)
	}
	return raw, nil
}
