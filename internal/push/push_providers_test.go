package push

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/smtp"
	"strings"
	"testing"
)

func TestAllNinePushProvidersAndCRUD(t *testing.T) {
	var hits []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits = append(hits, r.Method+" "+r.URL.Path+" "+r.Header.Get("Content-Type"))
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	d := NewDispatcher(nil)
	var smtpCalled bool
	d.smtpSend = func(addr string, _ smtp.Auth, from string, to []string, msg []byte) error {
		smtpCalled = true
		if !strings.Contains(string(msg), "Hello") || len(to) != 1 {
			t.Fatalf("unexpected smtp payload: addr=%s from=%s to=%v", addr, from, to)
		}
		return nil
	}

	// CRUD checks
	if err := d.Add(ChannelConfig{Name: ""}); err == nil {
		t.Fatal("expected error for empty name")
	}
	ch := ChannelConfig{Name: "gotify1", Type: "gotify", Enabled: true, Endpoint: srv.URL + "/message"}
	if err := d.Add(ch); err != nil {
		t.Fatalf("Add: %v", err)
	}
	if err := d.Add(ch); err == nil {
		t.Fatal("expected duplicate error")
	}
	if err := d.Update("missing", ch); err == nil {
		t.Fatal("expected update missing error")
	}
	if err := d.Update("gotify1", ChannelConfig{Type: "gotify", Enabled: true, Endpoint: srv.URL + "/message", Priority: 8}); err != nil {
		t.Fatalf("Update: %v", err)
	}
	if len(d.List()) != 1 {
		t.Fatalf("expected 1 channel")
	}

	ctx := context.Background()
	cases := []ChannelConfig{
		{Name: "wh", Type: "webhook", Enabled: true, URL: srv.URL + "/wh", Headers: map[string]string{"X-Test": "1"}},
		{Name: "tg", Type: "telegram", Enabled: true, URL: srv.URL, Token: "tok", ChatID: "123"},
		{Name: "bk", Type: "bark", Enabled: true, URL: srv.URL + "/bark"},
		{Name: "gt", Type: "gotify", Enabled: true, Endpoint: srv.URL + "/gotify"},
		{Name: "nf", Type: "ntfy", Enabled: true, ServerURL: srv.URL, Topic: "pbh", Token: "t", Priority: 4, Tags: "warning", Headers: map[string]string{"X-N": "1"}},
		{Name: "pd", Type: "pushdeer", Enabled: true, Endpoint: srv.URL + "/pushdeer", PushKey: "pk"},
		{Name: "pp", Type: "pushplus", Enabled: true, Endpoint: srv.URL + "/pushplus", Token: "tk", Topic: "tp", Channel: "wechat"},
		{Name: "sc", Type: "serverchan", Enabled: true, Endpoint: srv.URL + "/sc", SendKey: "SCT123"},
		{Name: "sm", Type: "smtp", Enabled: true, Host: "smtp.example.com", Port: 587, Auth: true, Username: "u", Password: "p", Sender: "a@b.c", Receivers: []string{"x@y.z"}},
	}
	for _, c := range cases {
		if err := d.SendOne(ctx, c, "Hello", "Body"); err != nil {
			t.Fatalf("SendOne(%s) failed: %v", c.Type, err)
		}
	}
	if !smtpCalled {
		t.Fatal("expected SMTP mock to be called")
	}
	if err := d.SendOne(ctx, ChannelConfig{Type: "smtp"}, "T", "B"); err == nil {
		t.Fatal("expected smtp missing host error")
	}
	if !d.Remove("gotify1") || d.Remove("gotify1") {
		t.Fatal("unexpected Remove return")
	}

	// ServerChan URL resolution variants
	if got := resolveServerChanURL("sctp123tABC", ""); !strings.Contains(got, "123.max.ft07.com") {
		t.Fatalf("unexpected max url: %s", got)
	}
	if got := resolveServerChanURL("sctp456XYZ", ""); !strings.Contains(got, "456.push.ft07.com") {
		t.Fatalf("unexpected push url: %s", got)
	}
	if got := resolveServerChanURL("SCT789", ""); !strings.Contains(got, "sctapi.ftqq.com") {
		t.Fatalf("unexpected sctapi url: %s", got)
	}
}
