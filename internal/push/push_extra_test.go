package push

import (
	"context"
	"testing"
)

func TestPushExtraErrorPaths(t *testing.T) {
	d := NewDispatcher(nil)
	ctx := context.Background()

	// Invalid URL in postJSON
	if err := d.SendOne(ctx, ChannelConfig{Type: "webhook", Enabled: true, URL: "http://[::1]:namedport"}, "t", "c"); err == nil {
		t.Fatal("expected invalid URL error")
	}
	// Network connection refused in postJSON
	if err := d.SendOne(ctx, ChannelConfig{Type: "webhook", Enabled: true, URL: "http://127.0.0.1:1/hook"}, "t", "c"); err == nil {
		t.Fatal("expected connection refused error")
	}
	// Telegram with empty URL (defaults to api.telegram.org) canceled immediately via context
	cctx, cancel := context.WithCancel(ctx)
	cancel()
	if err := d.SendOne(cctx, ChannelConfig{Type: "telegram", Enabled: true, Token: "tok", ChatID: "1"}, "t", "c"); err == nil {
		t.Fatal("expected canceled context error for telegram default URL")
	}
}
