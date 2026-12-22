package push

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

type ChannelConfig struct {
	Name    string `yaml:"name" json:"name"`
	Type    string `yaml:"type" json:"type"` // webhook, telegram, bark
	Enabled bool   `yaml:"enabled" json:"enabled"`
	URL     string `yaml:"url,omitempty" json:"url,omitempty"`
	Token   string `yaml:"token,omitempty" json:"token,omitempty"`
	ChatID  string `yaml:"chat-id,omitempty" json:"chatId,omitempty"`
}

type Dispatcher struct {
	channels   []ChannelConfig
	httpClient *http.Client
}

func NewDispatcher(channels []ChannelConfig) *Dispatcher {
	return &Dispatcher{
		channels:   channels,
		httpClient: &http.Client{Timeout: 15 * time.Second},
	}
}

func (d *Dispatcher) SendAll(ctx context.Context, title, content string) []error {
	var errs []error
	for _, ch := range d.channels {
		if !ch.Enabled {
			continue
		}
		if err := d.SendOne(ctx, ch, title, content); err != nil {
			errs = append(errs, fmt.Errorf("push %s (%s): %w", ch.Name, ch.Type, err))
		}
	}
	return errs
}

func (d *Dispatcher) SendOne(ctx context.Context, ch ChannelConfig, title, content string) error {
	switch strings.ToLower(ch.Type) {
	case "webhook":
		return d.sendWebhook(ctx, ch.URL, title, content)
	case "telegram":
		base := ch.URL
		if base == "" {
			base = "https://api.telegram.org"
		}
		endpoint := fmt.Sprintf("%s/bot%s/sendMessage", strings.TrimRight(base, "/"), ch.Token)
		return d.postJSON(ctx, endpoint, map[string]any{
			"chat_id": ch.ChatID,
			"text":    fmt.Sprintf("%s\n\n%s", title, content),
		})
	case "bark":
		return d.postJSON(ctx, ch.URL, map[string]any{
			"title": title,
			"body":  content,
		})
	default:
		return fmt.Errorf("unsupported push channel type: %q", ch.Type)
	}
}

func (d *Dispatcher) sendWebhook(ctx context.Context, url, title, content string) error {
	return d.postJSON(ctx, url, map[string]any{
		"title":     title,
		"content":   content,
		"timestamp": time.Now().UTC().Format(time.RFC3339),
		"source":    "PeerBanHelper-Go",
	})
}

func (d *Dispatcher) postJSON(ctx context.Context, url string, payload map[string]any) error {
	b, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(b))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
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
