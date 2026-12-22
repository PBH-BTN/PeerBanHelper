package push

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/smtp"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ChannelConfig supports all 9 upstream Java PBH push provider types:
// webhook, telegram, bark, gotify, ntfy, pushdeer, pushplus, serverchan, smtp.
type ChannelConfig struct {
	Name       string            `yaml:"name" json:"name"`
	Type       string            `yaml:"type" json:"type"`
	Enabled    bool              `yaml:"enabled" json:"enabled"`
	URL        string            `yaml:"url,omitempty" json:"url,omitempty"`
	Endpoint   string            `yaml:"endpoint,omitempty" json:"endpoint,omitempty"`
	ServerURL  string            `yaml:"server_url,omitempty" json:"server_url,omitempty"`
	Token      string            `yaml:"token,omitempty" json:"token,omitempty"`
	ChatID     string            `yaml:"chat-id,omitempty" json:"chatId,omitempty"`
	Topic      string            `yaml:"topic,omitempty" json:"topic,omitempty"`
	Channel    string            `yaml:"channel,omitempty" json:"channel,omitempty"`
	PushKey    string            `yaml:"pushkey,omitempty" json:"pushkey,omitempty"`
	SendKey    string            `yaml:"sendkey,omitempty" json:"sendkey,omitempty"`
	Priority   int               `yaml:"priority,omitempty" json:"priority,omitempty"`
	Tags       string            `yaml:"tags,omitempty" json:"tags,omitempty"`
	Host       string            `yaml:"host,omitempty" json:"host,omitempty"`
	Port       int               `yaml:"port,omitempty" json:"port,omitempty"`
	Auth       bool              `yaml:"auth,omitempty" json:"auth,omitempty"`
	Username   string            `yaml:"username,omitempty" json:"username,omitempty"`
	Password   string            `yaml:"password,omitempty" json:"password,omitempty"`
	Sender     string            `yaml:"sender,omitempty" json:"sender,omitempty"`
	SenderName string            `yaml:"sender_name,omitempty" json:"sender_name,omitempty"`
	Receivers  []string          `yaml:"receivers,omitempty" json:"receivers,omitempty"`
	Extra      map[string]any    `yaml:"extra,omitempty" json:"config,omitempty"`
	Headers    map[string]string `yaml:"headers,omitempty" json:"headers,omitempty"`
}

type Dispatcher struct {
	mu         sync.RWMutex
	channels   []ChannelConfig
	httpClient *http.Client
	smtpSend   func(addr string, a smtp.Auth, from string, to []string, msg []byte) error
}

func NewDispatcher(channels []ChannelConfig) *Dispatcher {
	cp := make([]ChannelConfig, len(channels))
	copy(cp, channels)
	return &Dispatcher{
		channels:   cp,
		httpClient: &http.Client{Timeout: 15 * time.Second},
		smtpSend:   smtp.SendMail,
	}
}

func (d *Dispatcher) List() []ChannelConfig {
	d.mu.RLock()
	defer d.mu.RUnlock()
	out := make([]ChannelConfig, len(d.channels))
	copy(out, d.channels)
	return out
}

func (d *Dispatcher) Add(ch ChannelConfig) error {
	if strings.TrimSpace(ch.Name) == "" {
		return fmt.Errorf("push channel name required")
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	for _, existing := range d.channels {
		if existing.Name == ch.Name {
			return fmt.Errorf("push channel %q already exists", ch.Name)
		}
	}
	d.channels = append(d.channels, ch)
	return nil
}

func (d *Dispatcher) Update(name string, ch ChannelConfig) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	for i, existing := range d.channels {
		if existing.Name == name {
			if ch.Name == "" {
				ch.Name = name
			}
			d.channels[i] = ch
			return nil
		}
	}
	return fmt.Errorf("push channel %q not found", name)
}

func (d *Dispatcher) Remove(name string) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	for i, existing := range d.channels {
		if existing.Name == name {
			d.channels = append(d.channels[:i], d.channels[i+1:]...)
			return true
		}
	}
	return false
}

func (d *Dispatcher) SendAll(ctx context.Context, title, content string) []error {
	channels := d.List()
	var errs []error
	for _, ch := range channels {
		if !ch.Enabled {
			continue
		}
		if err := d.SendOne(ctx, ch, title, content); err != nil {
			errs = append(errs, fmt.Errorf("push %s (%s): %w", ch.Name, ch.Type, err))
		}
	}
	return errs
}

var (
	serverChanMaxRe  = regexp.MustCompile(`^sctp(\d+)t`)
	serverChanPushRe = regexp.MustCompile(`^sctp(\d+)`)
)

func resolveServerChanURL(sendKey, customURL string) string {
	if customURL != "" {
		return customURL
	}
	trimmed := strings.TrimSpace(sendKey)
	if m := serverChanMaxRe.FindStringSubmatch(trimmed); len(m) == 2 {
		return fmt.Sprintf("https://%s.max.ft07.com/%s.send", m[1], trimmed)
	}
	if m := serverChanPushRe.FindStringSubmatch(trimmed); len(m) == 2 {
		return fmt.Sprintf("https://%s.push.ft07.com/send/%s.send", m[1], trimmed)
	}
	return fmt.Sprintf("https://sctapi.ftqq.com/%s.send", trimmed)
}

func (d *Dispatcher) SendOne(ctx context.Context, ch ChannelConfig, title, content string) error {
	switch strings.ToLower(strings.TrimSpace(ch.Type)) {
	case "webhook":
		u := firstNonEmpty(ch.URL, ch.Endpoint)
		return d.sendWebhook(ctx, u, title, content, ch.Headers)
	case "telegram":
		base := firstNonEmpty(ch.URL, ch.Endpoint, "https://api.telegram.org")
		endpoint := fmt.Sprintf("%s/bot%s/sendMessage", strings.TrimRight(base, "/"), ch.Token)
		return d.postJSON(ctx, endpoint, map[string]any{
			"chat_id": ch.ChatID,
			"text":    fmt.Sprintf("%s\n\n%s", title, content),
		}, ch.Headers)
	case "bark":
		u := firstNonEmpty(ch.URL, ch.Endpoint)
		return d.postJSON(ctx, u, map[string]any{
			"title": title,
			"body":  content,
		}, ch.Headers)
	case "gotify":
		u := firstNonEmpty(ch.Endpoint, ch.URL)
		prio := ch.Priority
		if prio == 0 {
			prio = 5
		}
		form := url.Values{}
		form.Set("title", title)
		form.Set("message", content)
		form.Set("priority", strconv.Itoa(prio))
		return d.postForm(ctx, u, form, ch.Headers)
	case "ntfy":
		base := firstNonEmpty(ch.ServerURL, ch.URL, ch.Endpoint, "https://ntfy.sh")
		endpoint := strings.TrimRight(base, "/") + "/" + strings.TrimLeft(ch.Topic, "/")
		headers := map[string]string{
			"Title": title,
		}
		if ch.Priority > 0 {
			headers["Priority"] = strconv.Itoa(ch.Priority)
		}
		if ch.Tags != "" {
			headers["Tags"] = ch.Tags
		}
		if ch.Token != "" {
			headers["Authorization"] = "Bearer " + ch.Token
		}
		for k, v := range ch.Headers {
			headers[k] = v
		}
		return d.postText(ctx, endpoint, content, headers)
	case "pushdeer":
		u := firstNonEmpty(ch.Endpoint, ch.URL, "https://api2.pushdeer.com/message/push")
		return d.postJSON(ctx, u, map[string]any{
			"pushkey": firstNonEmpty(ch.PushKey, ch.Token),
			"text":    title,
			"desp":    content,
			"type":    "markdown",
		}, ch.Headers)
	case "pushplus":
		u := firstNonEmpty(ch.Endpoint, ch.URL, "https://www.pushplus.plus/send")
		payload := map[string]any{
			"token":    ch.Token,
			"title":    title,
			"content":  content,
			"template": "markdown",
		}
		if ch.Topic != "" {
			payload["topic"] = ch.Topic
		}
		if ch.Channel != "" {
			payload["channel"] = ch.Channel
		}
		return d.postJSON(ctx, u, payload, ch.Headers)
	case "serverchan":
		u := resolveServerChanURL(firstNonEmpty(ch.SendKey, ch.Token), firstNonEmpty(ch.Endpoint, ch.URL))
		return d.postJSON(ctx, u, map[string]any{
			"title": title,
			"desp":  content,
		}, ch.Headers)
	case "smtp":
		return d.sendSMTP(ch, title, content)
	default:
		return fmt.Errorf("unsupported push channel type: %q", ch.Type)
	}
}

func (d *Dispatcher) sendSMTP(ch ChannelConfig, title, content string) error {
	if ch.Host == "" || len(ch.Receivers) == 0 {
		return fmt.Errorf("smtp host and receivers required")
	}
	port := ch.Port
	if port <= 0 {
		port = 587
	}
	addr := net.JoinHostPort(ch.Host, strconv.Itoa(port))
	from := firstNonEmpty(ch.Sender, ch.Username, "peerbanhelper@localhost")
	var auth smtp.Auth
	if ch.Auth || ch.Username != "" {
		auth = smtp.PlainAuth("", ch.Username, ch.Password, ch.Host)
	}
	msg := fmt.Sprintf("From: %s\r\nTo: %s\r\nSubject: %s\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n%s",
		from, strings.Join(ch.Receivers, ", "), title, content)
	return d.smtpSend(addr, auth, from, ch.Receivers, []byte(msg))
}

func (d *Dispatcher) sendWebhook(ctx context.Context, targetURL, title, content string, headers map[string]string) error {
	return d.postJSON(ctx, targetURL, map[string]any{
		"title":     title,
		"content":   content,
		"timestamp": time.Now().UTC().Format(time.RFC3339),
		"source":    "PeerBanHelper-Go",
	}, headers)
}

func (d *Dispatcher) postJSON(ctx context.Context, targetURL string, payload map[string]any, headers map[string]string) error {
	b, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	return d.doPost(ctx, targetURL, "application/json", bytes.NewReader(b), headers)
}

func (d *Dispatcher) postForm(ctx context.Context, targetURL string, form url.Values, headers map[string]string) error {
	return d.doPost(ctx, targetURL, "application/x-www-form-urlencoded", strings.NewReader(form.Encode()), headers)
}

func (d *Dispatcher) postText(ctx context.Context, targetURL, body string, headers map[string]string) error {
	return d.doPost(ctx, targetURL, "text/plain; charset=utf-8", strings.NewReader(body), headers)
}

func (d *Dispatcher) doPost(ctx context.Context, targetURL, contentType string, body io.Reader, headers map[string]string) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, targetURL, body)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", contentType)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := d.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	return nil
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}
