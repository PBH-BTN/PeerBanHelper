package aria2next

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
)

// Client implements PeerBanHelper's Aria2Next JSON-RPC adapter.
type Client struct {
	cfg        config.DownloaderSettings
	rpcURL     string
	secret     string
	httpClient *http.Client
	reqID      atomic.Int64
}

func New(cfg config.DownloaderSettings) (downloader.Downloader, error) {
	endpoint := strings.TrimRight(strings.TrimSpace(cfg.Endpoint), "/")
	if endpoint == "" {
		return nil, fmt.Errorf("aria2next endpoint is required")
	}
	rpcURL := endpoint
	if !strings.HasSuffix(rpcURL, "/jsonrpc") {
		rpcURL += "/jsonrpc"
	}
	timeout := 15 * time.Second
	if cfg.TimeoutMillis > 0 {
		timeout = time.Duration(cfg.TimeoutMillis) * time.Millisecond
	}
	return &Client{
		cfg:    cfg,
		rpcURL: rpcURL,
		secret: cfg.Password,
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
	return domain.FlagReadPeerSpeed | domain.FlagLiveUpdateBTBanList | domain.FlagUnbanIP
}
func (c *Client) Close() error {
	c.httpClient.CloseIdleConnections()
	return nil
}

func (c *Client) Login(ctx context.Context) error {
	_, err := c.call(ctx, "aria2.getVersion", nil)
	return err
}

func (c *Client) ListTorrents(ctx context.Context) ([]domain.Torrent, error) {
	raw, err := c.call(ctx, "aria2.tellActive", []any{
		[]string{"gid", "infoHash", "bittorrent", "totalLength", "completedLength", "uploadSpeed", "downloadSpeed", "status"},
	})
	if err != nil {
		return nil, err
	}
	var items []struct {
		GID             string `json:"gid"`
		InfoHash        string `json:"infoHash"`
		TotalLength     string `json:"totalLength"`
		CompletedLength string `json:"completedLength"`
		UploadSpeed     string `json:"uploadSpeed"`
		DownloadSpeed   string `json:"downloadSpeed"`
		Status          string `json:"status"`
		BitTorrent      *struct {
			Info *struct {
				Name string `json:"name"`
			} `json:"info"`
		} `json:"bittorrent"`
	}
	if err := json.Unmarshal(raw, &items); err != nil {
		return nil, err
	}
	out := make([]domain.Torrent, 0, len(items))
	for _, it := range items {
		if it.InfoHash == "" {
			continue
		}
		size, _ := strconv.ParseInt(it.TotalLength, 10, 64)
		comp, _ := strconv.ParseInt(it.CompletedLength, 10, 64)
		upSpd, _ := strconv.ParseInt(it.UploadSpeed, 10, 64)
		dlSpd, _ := strconv.ParseInt(it.DownloadSpeed, 10, 64)
		var progress float64
		if size > 0 {
			progress = float64(comp) / float64(size)
		}
		name := it.InfoHash
		if it.BitTorrent != nil && it.BitTorrent.Info != nil && it.BitTorrent.Info.Name != "" {
			name = it.BitTorrent.Info.Name
		}
		out = append(out, domain.Torrent{
			ID:            it.GID,
			Hash:          it.InfoHash,
			Name:          name,
			Size:          size,
			CompletedSize: comp,
			Progress:      progress,
			UploadSpeed:   upSpd,
			DownloadSpeed: dlSpd,
			HasMetadata:   size > 0,
			State:         it.Status,
		})
	}
	return out, nil
}

func (c *Client) ListPeers(ctx context.Context, torrent domain.Torrent) ([]domain.Peer, error) {
	raw, err := c.call(ctx, "aria2.getPeers", []any{torrent.ID})
	if err != nil {
		return nil, err
	}
	var peers []struct {
		IP            string `json:"ip"`
		Port          string `json:"port"`
		PeerID        string `json:"peerId"`
		DownloadSpeed string `json:"downloadSpeed"`
		UploadSpeed   string `json:"uploadSpeed"`
	}
	if err := json.Unmarshal(raw, &peers); err != nil {
		return nil, err
	}
	out := make([]domain.Peer, 0, len(peers))
	for _, p := range peers {
		addr, ok := domain.ParsePeerAddr(p.IP)
		if !ok {
			continue
		}
		portNum, _ := strconv.ParseUint(p.Port, 10, 16)
		dlSpd, _ := strconv.ParseInt(p.DownloadSpeed, 10, 64)
		upSpd, _ := strconv.ParseInt(p.UploadSpeed, 10, 64)
		out = append(out, domain.Peer{
			Address:       addr,
			Port:          uint16(portNum),
			RawAddress:    p.IP,
			PeerID:        p.PeerID,
			DownloadSpeed: dlSpd,
			UploadSpeed:   upSpd,
		})
	}
	return out, nil
}

func (c *Client) SetBanList(ctx context.Context, full []netip.Prefix, _, _ []domain.BanMetadata) error {
	ips := make([]string, 0, len(full))
	for _, p := range full {
		if p.IsSingleIP() {
			ips = append(ips, p.Addr().String())
		} else {
			ips = append(ips, p.String())
		}
	}
	_, err := c.call(ctx, "aria2.setBtPeerBlocklist", []any{ips})
	return err
}

func (c *Client) Stats(ctx context.Context) (domain.DownloaderStats, error) {
	raw, err := c.call(ctx, "aria2.getGlobalStat", nil)
	if err != nil {
		return domain.DownloaderStats{}, err
	}
	var payload struct {
		DownloadSpeed string `json:"downloadSpeed"`
		UploadSpeed   string `json:"uploadSpeed"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return domain.DownloaderStats{}, nil
	}
	return domain.DownloaderStats{
		DownloadSpeed: func() int64 { v, _ := strconv.ParseInt(payload.DownloadSpeed, 10, 64); return v }(),
		UploadSpeed:   func() int64 { v, _ := strconv.ParseInt(payload.UploadSpeed, 10, 64); return v }(),
	}, nil
}

func (c *Client) call(ctx context.Context, method string, params []any) (json.RawMessage, error) {
	fullParams := make([]any, 0, len(params)+1)
	if c.secret != "" {
		fullParams = append(fullParams, "token:"+c.secret)
	}
	fullParams = append(fullParams, params...)

	payload, err := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"id":      fmt.Sprintf("pbh-%d", c.reqID.Add(1)),
		"method":  method,
		"params":  fullParams,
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
		return nil, fmt.Errorf("aria2next RPC %s: %w", method, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("aria2next RPC %s: status %d", method, resp.StatusCode)
	}
	var rpcResp struct {
		Result json.RawMessage `json:"result"`
		Error  any             `json:"error"`
	}
	if err := json.Unmarshal(raw, &rpcResp); err != nil {
		return nil, err
	}
	if rpcResp.Error != nil {
		return nil, fmt.Errorf("aria2next RPC %s error: %v", method, rpcResp.Error)
	}
	return rpcResp.Result, nil
}
