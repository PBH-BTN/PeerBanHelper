package btn

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// AbilityStatus mirrors Java's PBHBtnController ability status DTO.
type AbilityStatus struct {
	Name         string `json:"name"`
	DisplayName  string `json:"displayName"`
	Description  string `json:"description"`
	LastSuccess  bool   `json:"lastSuccess"`
	LastMessage  string `json:"lastMessage"`
	LastUpdateAt int64  `json:"lastUpdateAt"`
}

// Abilities returns all recorded BTN ability statuses.
func (c *Client) Abilities() []AbilityStatus {
	c.mu.RLock()
	defer c.mu.RUnlock()
	out := make([]AbilityStatus, 0, len(c.abilities))
	for _, a := range c.abilities {
		out = append(out, a)
	}
	return out
}

// SwarmPeerPayload mirrors Java's BtnSwarm / BtnSwarmPeerPing payload for BtnAbilitySubmitSwarm.
type SwarmPeerPayload struct {
	IP             string  `json:"ip"`
	Port           uint16  `json:"port"`
	TorrentID      string  `json:"torrent_identifier"`
	TorrentSize    int64   `json:"torrent_size"`
	Downloader     string  `json:"downloader"`
	DownloaderProg float64 `json:"downloader_progress"`
	PeerID         string  `json:"peer_id"`
	ClientName     string  `json:"client_name"`
	PeerProgress   float64 `json:"peer_progress"`
	Uploaded       int64   `json:"uploaded"`
	UploadedOffset int64   `json:"uploaded_offset"`
	Downloaded     int64   `json:"downloaded"`
	DownloadOffset int64   `json:"downloaded_offset"`
	LastFlags      string  `json:"last_flags"`
	FirstTimeSeen  int64   `json:"first_time_seen"`
	LastTimeSeen   int64   `json:"last_time_seen"`
}

// SubmitSwarm implements Java's BtnAbilitySubmitSwarm.
func (c *Client) SubmitSwarm(ctx context.Context, peers []SwarmPeerPayload) error {
	if !c.cfg.Enabled || !c.cfg.Submit || len(peers) == 0 {
		return nil
	}
	ep := c.abilityString("submit_swarm", "endpoint")
	if ep == "" {
		return nil
	}
	payload := map[string]any{"peers": peers}
	status, _, err := c.doJSON(ctx, http.MethodPost, ep, payload)
	if err != nil {
		c.recordAbility("BtnAbilitySubmitSwarm", "BTN Submit Swarm", "Submit tracked swarm peers", false, err.Error())
		return err
	}
	ok := status >= 200 && status < 300
	c.recordAbility("BtnAbilitySubmitSwarm", "BTN Submit Swarm", "Submit tracked swarm peers", ok, fmt.Sprintf("HTTP %d (%d peers)", status, len(peers)))
	if !ok {
		return fmt.Errorf("btn submit_swarm HTTP %d", status)
	}
	return nil
}

// QueryIP implements Java's BtnAbilityIpQuery.query(ip).
func (c *Client) QueryIP(ctx context.Context, ip string) (map[string]any, error) {
	ep := c.abilityString("ip_query", "endpoint")
	if ep == "" {
		return nil, fmt.Errorf("ip_query ability not configured")
	}
	target := strings.ReplaceAll(ep, "{ip}", url.PathEscape(ip))
	if target == ep {
		sep := "?"
		if strings.Contains(ep, "?") {
			sep = "&"
		}
		target = ep + sep + "ip=" + url.QueryEscape(ip)
	}
	status, body, err := c.doJSON(ctx, http.MethodGet, target, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("btn ip_query HTTP %d", status)
	}
	var out map[string]any
	if err := json.Unmarshal(body, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// QueryIPIframeURL returns the configured iframe URL for an IP (BtnAbilityIpQuery.iframeEndpoint).
func (c *Client) QueryIPIframeURL(ip string) string {
	ep := c.abilityString("ip_query", "iframe_endpoint")
	if ep == "" {
		return ""
	}
	if strings.Contains(ep, "{ip}") {
		return strings.ReplaceAll(ep, "{ip}", url.PathEscape(ip))
	}
	sep := "?"
	if strings.Contains(ep, "?") {
		sep = "&"
	}
	return ep + sep + "ip=" + url.QueryEscape(ip)
}

// LookupIPs queries the BTN ip_query lookup_endpoint.
func (c *Client) LookupIPs(ctx context.Context, ips []string) (map[string]any, error) {
	ep := c.abilityString("ip_query", "lookup_endpoint")
	if ep == "" {
		return nil, fmt.Errorf("ip_query lookup_endpoint not configured")
	}
	status, body, err := c.doJSON(ctx, http.MethodPost, ep, map[string]any{"ips": ips})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("btn lookup HTTP %d", status)
	}
	var out map[string]any
	if err := json.Unmarshal(body, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// QueryCommentCounts queries BTN comment counts for a batch of IPs.
func (c *Client) QueryCommentCounts(ctx context.Context, ips []string) (map[string]int64, error) {
	ep := c.abilityString("ip_query", "comment_counts_endpoint")
	if ep == "" {
		return map[string]int64{}, nil
	}
	status, body, err := c.doJSON(ctx, http.MethodPost, ep, map[string]any{"ips": ips})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("btn comment_counts HTTP %d", status)
	}
	var out map[string]int64
	if err := json.Unmarshal(body, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// CheckReconfigure implements Java's BtnAbilityReconfigure.checkIfReconfigure().
// Returns true if the remote reconfigure version changed and a full re-sync was triggered.
func (c *Client) CheckReconfigure(ctx context.Context) (bool, error) {
	if !c.cfg.Enabled || strings.TrimSpace(c.cfg.ConfigURL) == "" {
		return false, nil
	}
	prevVersion := c.abilityString("reconfigure", "version")
	status, body, err := c.doJSON(ctx, http.MethodGet, c.cfg.ConfigURL, nil)
	if err != nil {
		c.recordAbility("BtnAbilityReconfigure", "BTN Reconfigure", "Check remote configuration updates", false, err.Error())
		return false, err
	}
	if status < 200 || status >= 300 {
		c.recordAbility("BtnAbilityReconfigure", "BTN Reconfigure", "Check remote configuration updates", false, fmt.Sprintf("HTTP %d", status))
		return false, fmt.Errorf("reconfigure check HTTP %d", status)
	}
	var raw struct {
		Ability map[string]map[string]any `json:"ability"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return false, err
	}
	newVersion := ""
	if rec, ok := raw.Ability["reconfigure"]; ok {
		if v, ok := rec["version"].(string); ok {
			newVersion = v
		}
	}
	if newVersion != "" && newVersion != prevVersion {
		if err := c.SyncConfigAndRules(ctx); err != nil {
			c.recordAbility("BtnAbilityReconfigure", "BTN Reconfigure", "Check remote configuration updates", false, err.Error())
			return false, err
		}
		c.recordAbility("BtnAbilityReconfigure", "BTN Reconfigure", "Check remote configuration updates", true, "Reconfigured to version "+newVersion)
		return true, nil
	}
	c.recordAbility("BtnAbilityReconfigure", "BTN Reconfigure", "Check remote configuration updates", true, "Up to date ("+prevVersion+")")
	return false, nil
}

func (c *Client) abilityString(abilityKey, field string) string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	if c.rawAbilities == nil {
		return ""
	}
	ab, ok := c.rawAbilities[abilityKey]
	if !ok {
		return ""
	}
	if s, ok := ab[field].(string); ok {
		return s
	}
	return ""
}

func (c *Client) recordAbility(name, display, desc string, success bool, msg string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.abilities == nil {
		c.abilities = make(map[string]AbilityStatus)
	}
	c.abilities[name] = AbilityStatus{
		Name:         name,
		DisplayName:  display,
		Description:  desc,
		LastSuccess:  success,
		LastMessage:  msg,
		LastUpdateAt: time.Now().UnixMilli(),
	}
}
