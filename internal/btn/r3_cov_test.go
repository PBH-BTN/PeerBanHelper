package btn

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestAbilitiesEdgeCases(t *testing.T) {
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls++
		if calls == 1 {
			_, _ = w.Write([]byte(`{"ability":{"reconfigure":{"version":"v2"}}}`))
			return
		}
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer srv.Close()

	c := NewClient(Config{Enabled: true, ConfigURL: srv.URL, AppID: "a", AppSecret: "s"})
	if got := c.abilityString("nonexistent", "endpoint"); got != "" {
		t.Fatalf("expected empty, got %q", got)
	}
	// First call returns new version v2 -> triggers SyncConfigAndRules which hits 500 (covers L191)
	if _, err := c.CheckReconfigure(context.Background()); err == nil {
		t.Fatal("expected CheckReconfigure error when SyncConfigAndRules fails")
	}
	// Next call hits 500 directly
	if _, err := c.CheckReconfigure(context.Background()); err == nil {
		t.Fatal("expected CheckReconfigure error on 500")
	}
	// rawAbilities with non-string field (covers L214)
	c.mu.Lock()
	c.rawAbilities = map[string]map[string]any{
		"submit_swarm": {"endpoint": srv.URL, "num": 42},
		"heartbeat":    {"endpoint": srv.URL},
	}
	c.mu.Unlock()
	if got := c.abilityString("submit_swarm", "num"); got != "" {
		t.Fatalf("expected empty for non-string field, got %q", got)
	}
	_ = c.SubmitSwarm(context.Background(), []SwarmPeerPayload{{IP: "1.2.3.4", Port: 6881}})
	_ = c.SendHeartbeat(context.Background())
	if _, err := c.QueryIP(context.Background(), "1.2.3.4"); err == nil {
		t.Fatal("expected QueryIP error when unconfigured")
	}
}
