package btn

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBTNExtraErrorPaths(t *testing.T) {
	ctx := context.Background()
	mode := "badcfg"

	var srvURL string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/cfg":
			switch mode {
			case "badcfg":
				_, _ = w.Write([]byte("{bad"))
			case "badrules":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{"rules": map[string]any{"endpoint": srvURL + "/rules-bad"}},
				})
			case "failrules":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{"rules": map[string]any{"endpoint": srvURL + "/rules-500"}},
				})
			case "failallow":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{"ip_allowlist": map[string]any{"endpoint": srvURL + "/rules-500"}},
				})
			case "faildeny":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{"ip_denylist": map[string]any{"endpoint": srvURL + "/rules-500"}},
				})
			case "failperm":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{"ip_permissivelist": map[string]any{"endpoint": srvURL + "/rules-500"}},
				})
			case "nohdr":
				_ = json.NewEncoder(w).Encode(map[string]any{
					"ability": map[string]any{
						"ip_allowlist": map[string]any{"endpoint": srvURL + "/allow-nohdr"},
						"heartbeat":    map[string]any{"endpoint": srvURL + "/rules-500"},
					},
				})
			}
		case "/allow-nohdr":
			_, _ = w.Write([]byte("1.1.1.1\n"))
		case "/rules-bad":
			_, _ = w.Write([]byte("{bad"))
		case "/rules-500":
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer srv.Close()
	srvURL = srv.URL

	c := NewClient(Config{Enabled: true, Submit: true, ConfigURL: srv.URL + "/cfg"})

	// OnlineRule with nil cloudRule
	c.cloudRule.Store(nil)
	or := NewOnlineRule(c, time.Hour)
	if res := or.Check(ctx, "dl", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("expected NoAction when cloudRule is nil")
	}
	c.cloudRule.Store(&CloudRules{PortRules: make(map[uint16]string)})

	// Disabled OnlineRule
	cOff := NewClient(Config{Enabled: false})
	orOff := NewOnlineRule(cOff, time.Hour)
	if res := orOff.Check(ctx, "dl", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("1.2.3.4")}); res.Action != domain.ActionNoAction {
		t.Fatal("expected NoAction when BTN disabled")
	}

	// SubmitBans with Submit=true but no configured submit_bans endpoint -> nil
	if err := c.SubmitBans(ctx, []domain.BanMetadata{{Context: "x"}}); err != nil {
		t.Fatalf("expected nil when submit endpoint empty, got %v", err)
	}

	// Helpers edge cases
	if got := appendRevQuery("://bad-url", "v1"); got != "://bad-url" {
		t.Fatalf("appendRevQuery bad url = %q", got)
	}
	if decodeRuleGroups(nil) != nil || decodeRuleGroups(json.RawMessage("null")) != nil || decodeRuleGroups(json.RawMessage("123")) != nil {
		t.Fatal("decodeRuleGroups should return nil on empty/null/scalar")
	}

	// Error paths for config, allowlist, denylist, permissivelist, rules, heartbeat
	for _, m := range []string{"badcfg", "badrules", "failrules", "failallow", "faildeny", "failperm"} {
		mode = m
		if err := c.SyncConfigAndRules(ctx); err == nil {
			t.Fatalf("expected error in mode %s", m)
		}
	}

	// Missing X-BTN-ContentVersion header + failing heartbeat
	mode = "nohdr"
	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("nohdr sync failed: %v", err)
	}
	if err := c.SendHeartbeat(ctx); err == nil {
		t.Fatal("expected heartbeat HTTP 500 error")
	}

	// Invalid URL in do()
	cBad := NewClient(Config{Enabled: true, ConfigURL: "http://[::1]:namedport"})
	if err := cBad.SyncConfigAndRules(ctx); err == nil {
		t.Fatal("expected invalid URL error")
	}
}
