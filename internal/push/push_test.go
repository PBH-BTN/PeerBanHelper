package push

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestPushDispatcherAllChannels(t *testing.T) {
	ctx := context.Background()
	var hits int
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/fail" {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		hits++
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	d := NewDispatcher([]ChannelConfig{
		{Name: "off", Type: "webhook", Enabled: false, URL: srv.URL + "/ok"},
		{Name: "wh", Type: "webhook", Enabled: true, URL: srv.URL + "/ok"},
		{Name: "bark", Type: "bark", Enabled: true, URL: srv.URL + "/bark"},
		{Name: "tg", Type: "telegram", Enabled: true, URL: srv.URL + "/tg", ChatID: "123"},
		{Name: "bad", Type: "webhook", Enabled: true, URL: srv.URL + "/fail"},
		{Name: "unknown", Type: "carrier-pigeon", Enabled: true},
	})

	errs := d.SendAll(ctx, "Alert", "Peer banned")
	if hits != 3 || len(errs) != 2 {
		t.Fatalf("SendAll hits=%d errs=%v", hits, errs)
	}
}
