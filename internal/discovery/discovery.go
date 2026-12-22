package discovery

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"
)

// DiscoveredDownloader mirrors Java's util/DownloaderDiscovery.java result item.
type DiscoveredDownloader struct {
	Type     string `json:"type"`
	Endpoint string `json:"endpoint"`
	Host     string `json:"host"`
	Port     int    `json:"port"`
}

var defaultProbePorts = []int{8080, 8081, 9091, 8112, 6800, 62500}

// Scan probes localhost (or custom host/ports) for running BitTorrent downloader WebUIs.
func Scan(ctx context.Context, host string, ports []int) []DiscoveredDownloader {
	if strings.TrimSpace(host) == "" {
		host = "127.0.0.1"
	}
	if len(ports) == 0 {
		ports = defaultProbePorts
	}
	client := &http.Client{Timeout: 800 * time.Millisecond}
	var (
		mu  sync.Mutex
		wg  sync.WaitGroup
		out []DiscoveredDownloader
	)
	for _, port := range ports {
		wg.Add(1)
		go func(p int) {
			defer wg.Done()
			if found, ok := probePort(ctx, client, host, p); ok {
				mu.Lock()
				out = append(out, found)
				mu.Unlock()
			}
		}(port)
	}
	wg.Wait()
	return out
}

func probePort(ctx context.Context, client *http.Client, host string, port int) (DiscoveredDownloader, bool) {
	base := fmt.Sprintf("http://%s:%d", host, port)
	probes := []struct {
		dlType string
		path   string
		match  func(resp *http.Response) bool
	}{
		{
			dlType: "qbittorrent",
			path:   "/api/v2/app/webapiVersion",
			match: func(r *http.Response) bool {
				return r.StatusCode == http.StatusOK || r.StatusCode == http.StatusForbidden
			},
		},
		{
			dlType: "transmission",
			path:   "/transmission/rpc",
			match: func(r *http.Response) bool {
				return r.StatusCode == http.StatusConflict || r.Header.Get("X-Transmission-Session-Id") != ""
			},
		},
		{
			dlType: "deluge",
			path:   "/json",
			match: func(r *http.Response) bool {
				return r.StatusCode == http.StatusOK && strings.Contains(strings.ToLower(r.Header.Get("Content-Type")), "json")
			},
		},
	}
	for _, pr := range probes {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+pr.path, nil)
		if err != nil {
			continue
		}
		resp, err := client.Do(req)
		if err != nil {
			continue
		}
		_ = resp.Body.Close()
		if pr.match(resp) {
			ep := base
			if pr.dlType == "transmission" {
				ep = base + "/transmission/rpc"
			}
			return DiscoveredDownloader{
				Type:     pr.dlType,
				Endpoint: ep,
				Host:     host,
				Port:     port,
			}, true
		}
	}
	return DiscoveredDownloader{}, false
}
