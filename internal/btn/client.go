package btn

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

const ProtocolVersion = 24

type Config struct {
	Enabled            bool   `yaml:"enabled" json:"enabled"`
	Submit             bool   `yaml:"submit" json:"submit"`
	ConfigURL          string `yaml:"config-url" json:"configUrl"`
	AppID              string `yaml:"app-id" json:"appId"`
	AppSecret          string `yaml:"app-secret" json:"appSecret"`
	AllowScriptExecute bool   `yaml:"allow-script-execute" json:"allowScriptExecute"`
	UserAgent          string `yaml:"-" json:"-"`
	InstallationID     string `yaml:"-" json:"-"`
}

type ServerConfig struct {
	MinProtocolVersion int                     `json:"min_protocol_version"`
	MaxProtocolVersion int                     `json:"max_protocol_version"`
	Abilities          map[string]AbilityEntry `json:"ability"`
}

type AbilityEntry struct {
	ConfigKey          string `json:"config_key"`
	Endpoint           string `json:"endpoint"`
	Interval           int64  `json:"interval"`
	RandomInitialDelay int64  `json:"random_initial_delay"`
	Version            string `json:"version"`
	MultiIf            bool   `json:"multi_if"`
	PowCaptcha         bool   `json:"pow_captcha"`
}

type compiledRule struct {
	group   string
	method  string
	content string
	re      *regexp.Regexp
}

func compileRuleEntry(group, raw string) (compiledRule, bool) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return compiledRule{}, false
	}
	var spec struct {
		Method  string `json:"method"`
		Content string `json:"content"`
	}
	if strings.HasPrefix(raw, "{") && json.Unmarshal([]byte(raw), &spec) == nil && spec.Content != "" {
		r := compiledRule{
			group:   group,
			method:  strings.ToUpper(strings.TrimSpace(spec.Method)),
			content: spec.Content,
		}
		if r.method == "REGEX" {
			re, err := regexp.Compile("(?i)" + r.content)
			if err != nil {
				return compiledRule{}, false
			}
			r.re = re
		}
		return r, true
	}
	return compiledRule{group: group, method: "CONTAINS", content: raw}, true
}

func (r compiledRule) match(target string) bool {
	if target == "" {
		return false
	}
	tl := strings.ToLower(target)
	cl := strings.ToLower(r.content)
	switch r.method {
	case "STARTS_WITH":
		return strings.HasPrefix(tl, cl)
	case "ENDS_WITH":
		return strings.HasSuffix(tl, cl)
	case "EQUALS":
		return tl == cl
	case "REGEX":
		return r.re != nil && r.re.MatchString(target)
	default:
		return strings.Contains(tl, cl)
	}
}

type namedIPRule struct {
	group  string
	prefix netip.Prefix
}

type CloudRules struct {
	Version            string
	AllowListVersion   string
	DenyListVersion    string
	PermissiveVersion  string
	IPAllowList        []netip.Prefix
	IPDenyList         []netip.Prefix
	IPPermissiveList   []netip.Prefix
	IPRules            []namedIPRule
	PeerIDRules        []compiledRule
	ClientNameRules    []compiledRule
	PortRules          map[uint16]string
}

type Status struct {
	Enabled               bool      `json:"enabled"`
	SubmitEnabled         bool      `json:"submitEnabled"`
	ConfigURL             string    `json:"configUrl"`
	Connected             bool      `json:"connected"`
	MinProtocolVersion    int       `json:"minProtocolVersion,omitempty"`
	MaxProtocolVersion    int       `json:"maxProtocolVersion,omitempty"`
	ExternalIP            string    `json:"externalIp,omitempty"`
	RuleVersion           string    `json:"ruleVersion"`
	RuleCount             int       `json:"ruleCount"`
	AllowListCount        int       `json:"allowListCount"`
	DenyListCount         int       `json:"denyListCount"`
	PermissiveListCount   int       `json:"permissiveListCount"`
	PeerIdentityRuleCount int       `json:"peerIdentityRuleCount"`
	LastSyncAt            time.Time `json:"lastSyncAt,omitempty"`
	LastError             string    `json:"lastError,omitempty"`
}

// Client manages BTN protocol v20-24 negotiation, cloud rule sync, heartbeat, and telemetry submission.
type Client struct {
	rawAbilities map[string]map[string]any
	abilities    map[string]AbilityStatus
	cfg        Config
	httpClient *http.Client

	mu        sync.RWMutex
	srvCfg    *ServerConfig
	status    Status
	cloudRule atomic.Pointer[CloudRules]
}

func NewClient(cfg Config) *Client {
	c := &Client{
		cfg: cfg,
		httpClient: &http.Client{
			Timeout: 20 * time.Second,
		},
		status: Status{
			Enabled:       cfg.Enabled,
			SubmitEnabled: cfg.Submit,
			ConfigURL:     cfg.ConfigURL,
		},
	}
	c.cloudRule.Store(&CloudRules{PortRules: make(map[uint16]string)})
	return c
}

func (c *Client) Status() Status {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.status
}

func (c *Client) SyncConfigAndRules(ctx context.Context) error {
	if !c.cfg.Enabled || strings.TrimSpace(c.cfg.ConfigURL) == "" {
		return nil
	}
	raw, _, _, err := c.do(ctx, http.MethodGet, c.cfg.ConfigURL, nil)
	if err != nil {
		c.setError(err)
		return err
	}
	var srvCfg ServerConfig
	var rawAbilityWrap struct {
		Ability map[string]map[string]any `json:"ability"`
	}
	if json.Unmarshal(raw, &rawAbilityWrap) == nil && rawAbilityWrap.Ability != nil {
		c.mu.Lock()
		c.rawAbilities = rawAbilityWrap.Ability
		c.mu.Unlock()
	}
	if err := json.Unmarshal(raw, &srvCfg); err != nil {
		c.setError(err)
		return fmt.Errorf("decode btn config: %w", err)
	}

	c.mu.Lock()
	c.srvCfg = &srvCfg
	c.status.Connected = true
	c.status.MinProtocolVersion = srvCfg.MinProtocolVersion
	c.status.MaxProtocolVersion = srvCfg.MaxProtocolVersion
	c.status.LastError = ""
	c.status.LastSyncAt = time.Now()
	c.mu.Unlock()

	cur := c.cloudRule.Load()
	next := &CloudRules{
		Version:           cur.Version,
		AllowListVersion:  cur.AllowListVersion,
		DenyListVersion:   cur.DenyListVersion,
		PermissiveVersion: cur.PermissiveVersion,
		IPAllowList:       cur.IPAllowList,
		IPDenyList:        cur.IPDenyList,
		IPPermissiveList:  cur.IPPermissiveList,
		IPRules:           cur.IPRules,
		PeerIDRules:       cur.PeerIDRules,
		ClientNameRules:   cur.ClientNameRules,
		PortRules:         cur.PortRules,
	}

	if ab, ok := srvCfg.Abilities["ip_allowlist"]; ok && ab.Endpoint != "" {
		prefixes, ver, changed, err := c.fetchPlainIPList(ctx, ab.Endpoint, next.AllowListVersion)
		if err != nil {
			c.setError(err)
			return err
		}
		if changed {
			next.IPAllowList = prefixes
			next.AllowListVersion = ver
		}
	}

	if ab, ok := srvCfg.Abilities["ip_denylist"]; ok && ab.Endpoint != "" {
		prefixes, ver, changed, err := c.fetchPlainIPList(ctx, ab.Endpoint, next.DenyListVersion)
		if err != nil {
			c.setError(err)
			return err
		}
		if changed {
			next.IPDenyList = prefixes
			next.DenyListVersion = ver
		}
	}

	if ab, ok := srvCfg.Abilities["ip_permissivelist"]; ok && ab.Endpoint != "" {
		prefixes, ver, changed, err := c.fetchPlainIPList(ctx, ab.Endpoint, next.PermissiveVersion)
		if err != nil {
			c.setError(err)
			return err
		}
		if changed {
			next.IPPermissiveList = prefixes
			next.PermissiveVersion = ver
		}
	}

	// BTN v20-24 uses "rule_peer_identity"; legacy servers use "rules"
	ruleEndpoint := ""
	if ab, ok := srvCfg.Abilities["rule_peer_identity"]; ok && ab.Endpoint != "" {
		ruleEndpoint = ab.Endpoint
	} else if ab, ok := srvCfg.Abilities["rules"]; ok && ab.Endpoint != "" {
		ruleEndpoint = ab.Endpoint
	}
	if ruleEndpoint != "" {
		if err := c.fetchPeerIdentityRules(ctx, ruleEndpoint, next); err != nil {
			c.setError(err)
			return err
		}
	}

	c.cloudRule.Store(next)

	peerIDCount := len(next.IPRules) + len(next.PeerIDRules) + len(next.ClientNameRules) + len(next.PortRules)
	c.mu.Lock()
	c.status.RuleVersion = next.Version
	c.status.AllowListCount = len(next.IPAllowList)
	c.status.DenyListCount = len(next.IPDenyList)
	c.status.PermissiveListCount = len(next.IPPermissiveList)
	c.status.PeerIdentityRuleCount = peerIDCount
	c.status.RuleCount = len(next.IPAllowList) + len(next.IPDenyList) + len(next.IPPermissiveList) + peerIDCount
	c.status.LastSyncAt = time.Now()
	c.mu.Unlock()

	if ab, ok := srvCfg.Abilities["heartbeat"]; ok && ab.Endpoint != "" {
		_ = c.SendHeartbeat(ctx)
	}
	return nil
}

func appendRevQuery(endpoint, rev string) string {
	if rev == "" {
		rev = "initial"
	}
	u, err := url.Parse(endpoint)
	if err != nil {
		return endpoint
	}
	q := u.Query()
	q.Set("rev", rev)
	u.RawQuery = q.Encode()
	return u.String()
}

func (c *Client) fetchPlainIPList(ctx context.Context, endpoint, currentVer string) ([]netip.Prefix, string, bool, error) {
	raw, hdr, code, err := c.do(ctx, http.MethodGet, appendRevQuery(endpoint, currentVer), nil)
	if err != nil {
		return nil, currentVer, false, err
	}
	if code == http.StatusNotModified || code == http.StatusNoContent {
		return nil, currentVer, false, nil
	}
	var prefixes []netip.Prefix
	sc := bufio.NewScanner(bytes.NewReader(raw))
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if p, ok := parsePrefixOrIP(line); ok {
			prefixes = append(prefixes, p)
		}
	}
	ver := hdr.Get("X-BTN-ContentVersion")
	if ver == "" {
		ver = currentVer
	}
	return prefixes, ver, true, nil
}

func parsePrefixOrIP(s string) (netip.Prefix, bool) {
	s = strings.TrimSpace(s)
	if p, err := netip.ParsePrefix(s); err == nil {
		return p.Masked(), true
	}
	if a, err := netip.ParseAddr(s); err == nil {
		a = a.Unmap()
		return netip.PrefixFrom(a, a.BitLen()), true
	}
	return netip.Prefix{}, false
}

func decodeRuleGroups(raw json.RawMessage) map[string][]string {
	if len(raw) == 0 || string(raw) == "null" {
		return nil
	}
	var m map[string][]string
	if err := json.Unmarshal(raw, &m); err == nil {
		return m
	}
	var flat []string
	if err := json.Unmarshal(raw, &flat); err == nil && len(flat) > 0 {
		return map[string][]string{"default": flat}
	}
	return nil
}

func (c *Client) fetchPeerIdentityRules(ctx context.Context, endpoint string, dst *CloudRules) error {
	raw, hdr, code, err := c.do(ctx, http.MethodGet, appendRevQuery(endpoint, dst.Version), nil)
	if err != nil {
		return err
	}
	if code == http.StatusNotModified || code == http.StatusNoContent {
		return nil
	}
	var payload struct {
		Version    string           `json:"version"`
		IPs        json.RawMessage  `json:"ip"`
		PeerIDs    json.RawMessage  `json:"peer_id"`
		Clients    json.RawMessage  `json:"client_name"`
		Ports      map[string][]int `json:"port"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return fmt.Errorf("decode btn rules: %w", err)
	}
	if payload.Version != "" {
		dst.Version = payload.Version
	} else if v := hdr.Get("X-BTN-ContentVersion"); v != "" {
		dst.Version = v
	}

	dst.IPRules = nil
	for grp, items := range decodeRuleGroups(payload.IPs) {
		for _, s := range items {
			if p, ok := parsePrefixOrIP(s); ok {
				dst.IPRules = append(dst.IPRules, namedIPRule{group: grp, prefix: p})
			}
		}
	}

	dst.PeerIDRules = nil
	for grp, items := range decodeRuleGroups(payload.PeerIDs) {
		for _, s := range items {
			if r, ok := compileRuleEntry(grp, s); ok {
				dst.PeerIDRules = append(dst.PeerIDRules, r)
			}
		}
	}

	dst.ClientNameRules = nil
	for grp, items := range decodeRuleGroups(payload.Clients) {
		for _, s := range items {
			if r, ok := compileRuleEntry(grp, s); ok {
				dst.ClientNameRules = append(dst.ClientNameRules, r)
			}
		}
	}

	dst.PortRules = make(map[uint16]string)
	for grp, ports := range payload.Ports {
		for _, p := range ports {
			if p > 0 && p <= 65535 {
				dst.PortRules[uint16(p)] = grp
			}
		}
	}
	return nil
}

func (c *Client) SendHeartbeat(ctx context.Context) error {
	c.mu.RLock()
	var endpoint string
	if c.srvCfg != nil {
		if ab, ok := c.srvCfg.Abilities["heartbeat"]; ok {
			endpoint = ab.Endpoint
		}
	}
	c.mu.RUnlock()
	if endpoint == "" {
		return nil
	}
	raw, _, _, err := c.do(ctx, http.MethodPost, endpoint, []byte("{}"))
	if err != nil {
		return err
	}
	var resp struct {
		ExternalIP string `json:"external_ip"`
	}
	if json.Unmarshal(raw, &resp) == nil && resp.ExternalIP != "" {
		c.mu.Lock()
		c.status.ExternalIP = resp.ExternalIP
		c.mu.Unlock()
	}
	return nil
}

func (c *Client) SubmitBans(ctx context.Context, bans []domain.BanMetadata) error {
	if !c.cfg.Enabled || !c.cfg.Submit || len(bans) == 0 {
		return nil
	}
	c.mu.RLock()
	var endpoint string
	if c.srvCfg != nil {
		if ab, ok := c.srvCfg.Abilities["submit_bans"]; ok {
			endpoint = ab.Endpoint
		}
	}
	c.mu.RUnlock()
	if endpoint == "" {
		return nil
	}
	body, err := json.Marshal(map[string]any{
		"populate_time": time.Now().UnixMilli(),
		"bans":          bans,
	})
	if err != nil {
		return err
	}
	_, _, _, err = c.do(ctx, http.MethodPost, endpoint, body)
	return err
}

func (c *Client) do(ctx context.Context, method, rawURL string, payload []byte) ([]byte, http.Header, int, error) {
	var body io.Reader
	if payload != nil {
		body = bytes.NewReader(payload)
	}
	req, err := http.NewRequestWithContext(ctx, method, rawURL, body)
	if err != nil {
		return nil, nil, 0, err
	}
	ua := c.cfg.UserAgent
	if ua == "" {
		ua = fmt.Sprintf("PeerBanHelper-Go/9.7.2 BTN-Protocol/%d", ProtocolVersion)
	}
	req.Header.Set("User-Agent", ua)
	installID := c.cfg.InstallationID
	if installID == "" {
		installID = "peerbanhelper-go"
	}
	req.Header.Set("X-BTN-InstallationID", installID)
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.cfg.AppID != "" && c.cfg.AppSecret != "" {
		req.Header.Set("Authorization", fmt.Sprintf("Bearer %s@%s", c.cfg.AppID, c.cfg.AppSecret))
		req.Header.Set("BTN-AppID", c.cfg.AppID)
		req.Header.Set("BTN-AppSecret", c.cfg.AppSecret)
		req.Header.Set("X-BTN-AppID", c.cfg.AppID)
		req.Header.Set("X-BTN-AppSecret", c.cfg.AppSecret)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, nil, 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotModified || resp.StatusCode == http.StatusNoContent {
		return nil, resp.Header, resp.StatusCode, nil
	}
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, resp.Header, resp.StatusCode, fmt.Errorf("BTN %s %s: status %d", method, rawURL, resp.StatusCode)
	}
	return raw, resp.Header, resp.StatusCode, nil
}

func (c *Client) setError(err error) {
	c.mu.Lock()
	c.status.LastError = err.Error()
	c.mu.Unlock()
}

// OnlineRule adapts BTN cloud rules (allowlist, denylist, and peer identity rules) to rule.RuleModule.
type OnlineRule struct {
	client   *Client
	duration time.Duration
}

func NewOnlineRule(client *Client, duration time.Duration) *OnlineRule {
	return &OnlineRule{client: client, duration: duration}
}

func (r *OnlineRule) Name() string  { return "BtnNetworkOnline" }
func (r *OnlineRule) Enabled() bool { return r.client != nil && r.client.cfg.Enabled }

func (r *OnlineRule) Check(_ context.Context, _ string, _ domain.Torrent, peer domain.Peer) domain.CheckResult {
	if !r.Enabled() {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	rules := r.client.cloudRule.Load()
	if rules == nil {
		return domain.CheckResult{Action: domain.ActionNoAction}
	}
	if peer.Address.IsValid() {
		addr := peer.Address.Unmap()
		for _, p := range rules.IPAllowList {
			if p.Contains(addr) {
				return domain.CheckResult{
					ModuleName:  r.Name(),
					RuleName:    "btn:allowlist:" + p.String(),
					Action:      domain.ActionSkip,
					Description: fmt.Sprintf("Matched BTN IP allowlist %s", p),
				}
			}
		}
		for _, p := range rules.IPDenyList {
			if p.Contains(addr) {
				return domain.CheckResult{
					ModuleName:  r.Name(),
					RuleName:    "btn:denylist:" + p.String(),
					Action:      domain.ActionBan,
					Duration:    r.duration,
					Description: fmt.Sprintf("Matched BTN IP denylist %s", p),
				}
			}
		}
		for _, ir := range rules.IPRules {
			if ir.prefix.Contains(addr) {
				return domain.CheckResult{
					ModuleName:  r.Name(),
					RuleName:    "btn:ip:" + ir.group,
					Action:      domain.ActionBan,
					Duration:    r.duration,
					Description: fmt.Sprintf("Matched BTN cloud IP rule %s (%s, v%s)", ir.prefix, ir.group, rules.Version),
				}
			}
		}
	}
	for _, pr := range rules.PeerIDRules {
		if pr.match(peer.PeerID) {
			return domain.CheckResult{
				ModuleName:  r.Name(),
				RuleName:    "btn:peer_id:" + pr.group,
				Action:      domain.ActionBan,
				Duration:    r.duration,
				Description: fmt.Sprintf("Matched BTN cloud PeerID rule %q (%s)", pr.content, pr.group),
			}
		}
	}
	for _, cr := range rules.ClientNameRules {
		if cr.match(peer.ClientName) {
			return domain.CheckResult{
				ModuleName:  r.Name(),
				RuleName:    "btn:client:" + cr.group,
				Action:      domain.ActionBan,
				Duration:    r.duration,
				Description: fmt.Sprintf("Matched BTN cloud ClientName rule %q (%s)", cr.content, cr.group),
			}
		}
	}
	if grp, ok := rules.PortRules[peer.Port]; ok {
		return domain.CheckResult{
			ModuleName:  r.Name(),
			RuleName:    "btn:port:" + grp,
			Action:      domain.ActionBan,
			Duration:    r.duration,
			Description: fmt.Sprintf("Matched BTN cloud port rule %d (%s)", peer.Port, grp),
		}
	}
	return domain.CheckResult{Action: domain.ActionNoAction}
}

func (c *Client) doJSON(ctx context.Context, method, rawURL string, payload any) (int, []byte, error) {
	var body []byte
	if payload != nil {
		b, err := json.Marshal(payload)
		if err != nil {
			return 0, nil, err
		}
		body = b
	}
	respBody, _, status, err := c.do(ctx, method, rawURL, body)
	return status, respBody, err
}
