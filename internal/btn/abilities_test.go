package btn

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

)

func TestBTNAbilitiesSwarmIpQueryReconfigure(t *testing.T) {
	reconfVersion := "v1"
	var srvURL string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/config":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20,
				"max_protocol_version": 24,
				"ability": map[string]any{
					"submit_swarm": map[string]any{"endpoint": srvURL + "/swarm"},
					"ip_query": map[string]any{
						"endpoint":                srvURL + "/ip/{ip}",
						"iframe_endpoint":         srvURL + "/iframe/{ip}",
						"lookup_endpoint":         srvURL + "/lookup",
						"comment_counts_endpoint": srvURL + "/comments/count",
					},
					"reconfigure": map[string]any{"version": reconfVersion},
				},
			})
		case r.URL.Path == "/swarm":
			w.WriteHeader(http.StatusOK)
		case strings.HasPrefix(r.URL.Path, "/ip/"):
			_ = json.NewEncoder(w).Encode(map[string]any{"ip": "203.0.113.1", "score": 99})
		case r.URL.Path == "/lookup":
			_ = json.NewEncoder(w).Encode(map[string]any{"203.0.113.1": map[string]any{"banned": true}})
		case r.URL.Path == "/comments/count":
			_ = json.NewEncoder(w).Encode(map[string]int64{"203.0.113.1": 3})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()
	srvURL = srv.URL

	c := NewClient(Config{
		Enabled:   true,
		Submit:    true,
		ConfigURL: srv.URL + "/config",
		AppID:     "app",
		AppSecret: "sec",
	})
	ctx := context.Background()
	if err := c.SyncConfigAndRules(ctx); err != nil {
		t.Fatalf("SyncConfigAndRules: %v", err)
	}
	if err := c.SubmitSwarm(ctx, []SwarmPeerPayload{{IP: "203.0.113.1", Port: 6881}}); err != nil {
		t.Fatalf("SubmitSwarm: %v", err)
	}
	if res, err := c.QueryIP(ctx, "203.0.113.1"); err != nil || res["score"].(float64) != 99 {
		t.Fatalf("QueryIP: %v %+v", err, res)
	}
	if u := c.QueryIPIframeURL("203.0.113.1"); !strings.HasSuffix(u, "/iframe/203.0.113.1") {
		t.Fatalf("QueryIPIframeURL: %q", u)
	}
	if res, err := c.LookupIPs(ctx, []string{"203.0.113.1"}); err != nil || res["203.0.113.1"] == nil {
		t.Fatalf("LookupIPs: %v %+v", err, res)
	}
	if cnts, err := c.QueryCommentCounts(ctx, []string{"203.0.113.1"}); err != nil || cnts["203.0.113.1"] != 3 {
		t.Fatalf("QueryCommentCounts: %v %+v", err, cnts)
	}
	// Reconfigure unchanged
	if changed, err := c.CheckReconfigure(ctx); err != nil || changed {
		t.Fatalf("CheckReconfigure unchanged: changed=%v err=%v", changed, err)
	}
	// Reconfigure changed -> triggers SyncConfigAndRules
	reconfVersion = "v2"
	if changed, err := c.CheckReconfigure(ctx); err != nil || !changed {
		t.Fatalf("CheckReconfigure changed: changed=%v err=%v", changed, err)
	}
}

func TestBTNAbilitiesErrorAndFallbackBranches(t *testing.T) {
	ctx := context.Background()
	// Disabled client & unconfigured abilities
	off := NewClient(Config{Enabled: false})
	if err := off.SubmitSwarm(ctx, []SwarmPeerPayload{{IP: "1.1.1.1"}}); err != nil {
		t.Fatalf("disabled SubmitSwarm: %v", err)
	}
	if changed, err := off.CheckReconfigure(ctx); err != nil || changed {
		t.Fatalf("disabled CheckReconfigure: %v %v", changed, err)
	}
	if _, err := off.QueryIP(ctx, "1.1.1.1"); err == nil {
		t.Fatal("expected unconfigured QueryIP error")
	}
	if u := off.QueryIPIframeURL("1.1.1.1"); u != "" {
		t.Fatalf("expected empty iframe url, got %q", u)
	}
	if _, err := off.LookupIPs(ctx, []string{"1.1.1.1"}); err == nil {
		t.Fatal("expected unconfigured LookupIPs error")
	}
	if cnts, err := off.QueryCommentCounts(ctx, []string{"1.1.1.1"}); err != nil || len(cnts) != 0 {
		t.Fatalf("unconfigured QueryCommentCounts: %v %+v", err, cnts)
	}
	if abs := off.Abilities(); len(abs) != 0 {
		t.Fatalf("expected 0 abilities, got %d", len(abs))
	}

	// Query-param fallback (?ip= and &ip=) + HTTP 500 + invalid JSON
	var srvURL string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/cfg-ok":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20, "max_protocol_version": 24,
				"ability": map[string]any{
					"submit_swarm": map[string]any{"endpoint": srvURL + "/err500"},
					"ip_query": map[string]any{
						"endpoint":                srvURL + "/q?a=1",
						"iframe_endpoint":         srvURL + "/if?a=1",
						"lookup_endpoint":         srvURL + "/err500",
						"comment_counts_endpoint": srvURL + "/err500",
					},
				},
			})
		case "/q":
			_, _ = w.Write([]byte("not-json"))
		case "/err500":
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer srv.Close()
	srvURL = srv.URL

	c := NewClient(Config{Enabled: true, Submit: true, ConfigURL: srv.URL + "/cfg-ok", AppID: "a", AppSecret: "b"})
	_ = c.SyncConfigAndRules(ctx)
	if err := c.SubmitSwarm(ctx, []SwarmPeerPayload{{IP: "1.1.1.1"}}); err == nil {
		t.Fatal("expected 500 error from SubmitSwarm")
	}
	if len(c.Abilities()) == 0 {
		t.Fatal("expected recorded ability status")
	}
	if _, err := c.QueryIP(ctx, "1.1.1.1"); err == nil {
		t.Fatal("expected json decode error from QueryIP")
	}
	if u := c.QueryIPIframeURL("1.1.1.1"); !strings.Contains(u, "&ip=1.1.1.1") {
		t.Fatalf("expected &ip= fallback, got %q", u)
	}
	if _, err := c.LookupIPs(ctx, []string{"1.1.1.1"}); err == nil {
		t.Fatal("expected 500 error from LookupIPs")
	}
	if _, err := c.QueryCommentCounts(ctx, []string{"1.1.1.1"}); err == nil {
		t.Fatal("expected 500 error from QueryCommentCounts")
	}
	// Unreachable reconfigure URL
	cBad := NewClient(Config{Enabled: true, ConfigURL: "http://127.0.0.1:1/cfg"})
	if _, err := cBad.CheckReconfigure(ctx); err == nil {
		t.Fatal("expected error from unreachable CheckReconfigure")
	}
}

func TestBTNAbilitiesExtraDecodeAndReconfigureErrors(t *testing.T) {
	ctx := context.Background()
	var srvURL string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/cfg":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"min_protocol_version": 20, "max_protocol_version": 24,
				"ability": map[string]any{
					"ip_query": map[string]any{
						"endpoint":                srvURL + "/plain",
						"iframe_endpoint":         srvURL + "/iframe",
						"lookup_endpoint":         srvURL + "/badjson",
						"comment_counts_endpoint": srvURL + "/badjson",
					},
				},
			})
		case "/plain":
			w.WriteHeader(http.StatusInternalServerError)
		case "/badjson":
			_, _ = w.Write([]byte("not-json"))
		case "/reconf500":
			w.WriteHeader(http.StatusInternalServerError)
		case "/reconfbad":
			_, _ = w.Write([]byte("not-json"))
		}
	}))
	defer srv.Close()
	srvURL = srv.URL

	c := NewClient(Config{Enabled: true, Submit: true, ConfigURL: srv.URL + "/cfg", AppID: "a", AppSecret: "b"})
	_ = c.SyncConfigAndRules(ctx)
	if _, err := c.QueryIP(ctx, "1.2.3.4"); err == nil {
		t.Fatal("expected 500 error")
	}
	if u := c.QueryIPIframeURL("1.2.3.4"); !strings.Contains(u, "?ip=1.2.3.4") {
		t.Fatalf("expected ?ip= fallback, got %q", u)
	}
	if _, err := c.LookupIPs(ctx, []string{"1.2.3.4"}); err == nil {
		t.Fatal("expected badjson error")
	}
	if _, err := c.QueryCommentCounts(ctx, []string{"1.2.3.4"}); err == nil {
		t.Fatal("expected badjson error")
	}
	c500 := NewClient(Config{Enabled: true, ConfigURL: srv.URL + "/reconf500"})
	if _, err := c500.CheckReconfigure(ctx); err == nil {
		t.Fatal("expected 500 error")
	}
	cBad := NewClient(Config{Enabled: true, ConfigURL: srv.URL + "/reconfbad"})
	if _, err := cBad.CheckReconfigure(ctx); err == nil {
		t.Fatal("expected badjson error")
	}
}
