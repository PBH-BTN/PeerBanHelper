package deluge

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestDelugeClientFullFlow(t *testing.T) {
	ctx := context.Background()
	failMode := false
	rpcErrMode := false
	badJSONMode := false
	loginFalse := false
	var lastMethod string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		if badJSONMode {
			_, _ = w.Write([]byte("{bad-json"))
			return
		}
		var req struct {
			ID     int    `json:"id"`
			Method string `json:"method"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		lastMethod = req.Method
		if rpcErrMode {
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": nil, "error": map[string]any{"message": "boom"}})
			return
		}
		switch req.Method {
		case "core.get_session_status":
			_, _ = w.Write([]byte(`{"result":{"payload_download_rate":100,"payload_upload_rate":200,"total_download":1000,"total_upload":2000},"error":null}`))
		case "auth.login":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": !loginFalse, "error": nil})
		case "peerbanhelperadapter.get_active_torrents_info":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": req.ID, "error": nil,
				"result": map[string]any{
					"h1": map[string]any{
						"name": "iso", "total_size": 1000, "progress": 100.0, "upload_payload_rate": 10, "download_payload_rate": 20, "private": false, "state": "Seeding",
						"peers": []map[string]any{
							{"ip": "203.0.113.9:51413", "client": "qB", "progress": 0.5, "up_speed": 10, "down_speed": 5},
							{"ip": "[2001:db8::1]:6881", "client": "TR", "progress": 0.2},
							{"ip": "bad-addr", "client": "bad"},
						},
					},
				},
			})
		case "peerbanhelperadapter.ban_ips", "peerbanhelperadapter.unban_ips", "peerbanhelperadapter.replace_blocklist":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": true, "error": nil})
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{
		ID: "dg1", Name: "Deluge", Type: "deluge", Endpoint: srv.URL, Password: "pwd", IncrementBan: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "dg1" || dl.Name() != "Deluge" || dl.Type() != "deluge" || dl.IgnorePrivate() {
		t.Fatal("metadata mismatch")
	}
	_ = dl.Paused()
	_ = dl.Features()

	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login: %v", err)
	}
	tors, err := dl.ListTorrents(ctx)
	if err != nil || len(tors) != 1 {
		t.Fatalf("ListTorrents: %+v err=%v", tors, err)
	}
	peers, err := dl.ListPeers(ctx, tors[0])
	if err != nil || len(peers) != 2 {
		t.Fatalf("ListPeers: %+v err=%v", peers, err)
	}
	// Missing torrent hash returns nil, nil
	if none, err := dl.ListPeers(ctx, domain.Torrent{Hash: "missing"}); err != nil || none != nil {
		t.Fatalf("expected nil for missing hash, got %v err=%v", none, err)
	}

	// Incremental ban_ips
	meta := domain.BanMetadata{Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "203.0.113.9"}}}
	if err := dl.SetBanList(ctx, nil, []domain.BanMetadata{meta}, nil); err != nil || lastMethod != "peerbanhelperadapter.ban_ips" {
		t.Fatalf("incremental ban_ips failed: method=%s err=%v", lastMethod, err)
	}
	// Incremental unban_ips
	if err := dl.SetBanList(ctx, nil, nil, []domain.BanMetadata{meta}); err != nil || lastMethod != "peerbanhelperadapter.unban_ips" {
		t.Fatalf("incremental unban_ips failed: method=%s err=%v", lastMethod, err)
	}
	// Full replace_blocklist
	if err := dl.SetBanList(ctx, []netip.Prefix{netip.MustParsePrefix("203.0.113.9/32")}, nil, nil); err != nil || lastMethod != "peerbanhelperadapter.replace_blocklist" {
		t.Fatalf("replace_blocklist failed: method=%s err=%v", lastMethod, err)
	}
	if _, err := dl.Stats(ctx); err != nil {
		t.Fatalf("Stats: %v", err)
	}

	// auth.login returns false
	loginFalse = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected error when auth.login returns false")
	}
	loginFalse = false

	// RPC error response
	rpcErrMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected RPC error on Login")
	}
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected RPC error on ListTorrents")
	}
	if _, err := dl.ListPeers(ctx, tors[0]); err == nil {
		t.Fatal("expected RPC error on ListPeers")
	}
	rpcErrMode = false

	// Bad JSON
	badJSONMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected JSON decode error")
	}
	badJSONMode = false

	// HTTP 500
	failMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected error on 500")
	}

	if _, err := New(config.DownloaderSettings{}); err == nil {
		t.Fatal("expected empty endpoint error")
	}
}

func TestDelugeTimeoutBadURLAndBadResult(t *testing.T) {
	ctx := context.Background()
	badResSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"id": 1, "result": "not-a-map", "error": nil})
	}))
	defer badResSrv.Close()

	dl, err := New(config.DownloaderSettings{
		ID: "d2", Endpoint: badResSrv.URL, TimeoutMillis: 1500, VerifySSL: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected ListTorrents decode error")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{Hash: "h1"}); err == nil {
		t.Fatal("expected ListPeers decode error")
	}

	unreach, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"})
	if err := unreach.Login(ctx); err == nil {
		t.Fatal("expected network error")
	}
	badURL, _ := New(config.DownloaderSettings{ID: "b", Endpoint: "http://[::1]:namedport"})
	if err := badURL.Login(ctx); err == nil {
		t.Fatal("expected bad URL error")
	}
}
