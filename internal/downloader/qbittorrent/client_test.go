package qbittorrent

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestQBittorrentClientFullFlowAndErrors(t *testing.T) {
	ctx := context.Background()
	var bannedIPs string
	var incPeers string
	failMode := false
	badJSONMode := false
	var force403Get atomic.Int32
	var force403Post atomic.Int32
	banPeersFail := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		switch r.URL.Path {
		case "/api/v2/app/version":
			if _, err := r.Cookie("SID"); err != nil {
				w.WriteHeader(http.StatusForbidden)
				return
			}
			_, _ = w.Write([]byte("v5.0.0"))
		case "/api/v2/auth/login":
			if r.FormValue("username") == "bad" {
				_, _ = w.Write([]byte("Fails."))
				return
			}
			http.SetCookie(w, &http.Cookie{Name: "SID", Value: "abc"})
			_, _ = w.Write([]byte("Ok."))
		case "/api/v2/torrents/info":
			if force403Get.Load() > 0 {
				force403Get.Add(-1)
				w.WriteHeader(http.StatusForbidden)
				return
			}
			if badJSONMode {
				_, _ = w.Write([]byte("{not-json"))
				return
			}
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{"hash": "", "infohash_v1": "h1", "name": "iso", "size": 1000, "progress": 1.0, "upspeed": 50, "dlspeed": 0, "state": "uploading", "private": false},
			})
		case "/api/v2/sync/torrentPeers":
			if badJSONMode {
				_, _ = w.Write([]byte("{not-json"))
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"peers": map[string]any{
					"1": map[string]any{"ip": "203.0.113.10", "port": 51413, "client": "qB", "peer_id_client": "-qB-", "progress": 0.5, "uploaded": 100, "downloaded": 50, "up_speed": 10, "dl_speed": 5, "flags": "u"},
					"2": map[string]any{"ip": "not-an-ip.i2p", "port": 80},
				},
			})
		case "/api/v2/transfer/banPeers":
			if banPeersFail {
				w.WriteHeader(http.StatusInternalServerError)
				return
			}
			incPeers = r.FormValue("peers")
			_, _ = w.Write([]byte("Ok."))
		case "/api/v2/app/setPreferences":
			if force403Post.Load() > 0 {
				force403Post.Add(-1)
				w.WriteHeader(http.StatusForbidden)
				return
			}
			var prefs map[string]any
			_ = json.Unmarshal([]byte(r.FormValue("json")), &prefs)
			bannedIPs, _ = prefs["banned_IPs"].(string)
			_, _ = w.Write([]byte("Ok."))
		case "/api/v2/sync/maindata":
			if badJSONMode {
				_, _ = w.Write([]byte("{not-json"))
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"server_state": map[string]any{"alltime_ul": 100, "alltime_dl": 200, "up_info_speed": 10, "dl_info_speed": 20}})
		}
	}))
	defer srv.Close()

	
	dl, err := New(config.DownloaderSettings{
		ID: "qb1", Name: "qB", Type: "qbittorrent", Endpoint: srv.URL,
		Username: "admin", Password: "pwd", BasicAuthUser: "ba", BasicAuthPass: "bp",
		IncrementBan: true, IgnorePrivate: true, VerifySSL: false,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "qb1" || dl.Name() != "qB" || dl.Type() != "qbittorrent" || !dl.IgnorePrivate() || dl.Paused() {
		t.Fatal("metadata mismatch")
	}
	_ = dl.Features()

	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login: %v", err)
	}
	// Login when already authenticated (app/version returns 200)
	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login cached: %v", err)
	}

	// doGet 403 -> re-login -> doGetOnce retry succeeds
	force403Get.Store(1)
	tors, err := dl.ListTorrents(ctx)
	if err != nil || len(tors) != 1 || tors[0].Hash != "h1" {
		t.Fatalf("ListTorrents after 403 retry: %+v err=%v", tors, err)
	}

	// doGet 403 -> re-login -> doGetOnce still 403 -> error
	force403Get.Store(2)
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected error when retry GET also returns 403")
	}

	peers, err := dl.ListPeers(ctx, tors[0])
	if err != nil || len(peers) != 1 || peers[0].Address.String() != "203.0.113.10" {
		t.Fatalf("ListPeers: %+v err=%v", peers, err)
	}

	// Incremental ban (with one empty IP skipped + valid IPv6)
	emptyMeta := domain.BanMetadata{}
	meta := domain.BanMetadata{Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "2001:db8::1", Port: 0}}}
	if err := dl.SetBanList(ctx, []netip.Prefix{netip.MustParsePrefix("2001:db8::1/128")}, []domain.BanMetadata{emptyMeta, meta}, nil); err != nil {
		t.Fatalf("SetBanList incremental: %v", err)
	}
	if !strings.Contains(incPeers, "[2001:db8::1]:1") {
		t.Fatalf("expected IPv6 bracketed incremental peer, got %q", incPeers)
	}

	// Incremental ban fallback to full setPreferences when /transfer/banPeers fails + doPostForm 403 retry succeeds
	banPeersFail = true
	force403Post.Store(1)
	full := []netip.Prefix{
		netip.MustParsePrefix("203.0.113.10/32"),
		netip.MustParsePrefix("198.51.100.0/24"),
	}
	if err := dl.SetBanList(ctx, full, []domain.BanMetadata{meta}, nil); err != nil {
		t.Fatalf("SetBanList fallback after 403 retry: %v", err)
	}
	if !strings.Contains(bannedIPs, "203.0.113.10") || !strings.Contains(bannedIPs, "::ffff:cb00:710a") || !strings.Contains(bannedIPs, "198.51.100.0/24") {
		t.Fatalf("unexpected banned_IPs: %q", bannedIPs)
	}

	// doPostForm 403 retry fails on second attempt
	force403Post.Store(2)
	if err := dl.SetBanList(ctx, full, nil, []domain.BanMetadata{meta}); err == nil {
		t.Fatal("expected error when retry POST also returns 403")
	}
	banPeersFail = false

	st, err := dl.Stats(ctx)
	if err != nil || st.TotalUploaded != 100 || st.TotalDownloaded != 200 {
		t.Fatalf("Stats: %+v err=%v", st, err)
	}

	// Bad JSON decode branches
	badJSONMode = true
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected ListTorrents JSON decode error")
	}
	if _, err := dl.ListPeers(ctx, tors[0]); err == nil {
		t.Fatal("expected ListPeers JSON decode error")
	}
	if _, err := dl.Stats(ctx); err == nil {
		t.Fatal("expected Stats JSON decode error")
	}
	badJSONMode = false

	// Bad credentials & 403 re-login failure
	badDL, _ := New(config.DownloaderSettings{ID: "bad", Endpoint: srv.URL, Username: "bad", Password: "x"})
	if err := badDL.Login(ctx); err == nil {
		t.Fatal("expected login failure on Fails.")
	}
	force403Get.Store(1)
	if _, err := badDL.ListTorrents(ctx); err == nil {
		t.Fatal("expected doGet re-login failure")
	}
	force403Post.Store(1)
	if err := badDL.SetBanList(ctx, full, nil, nil); err == nil {
		t.Fatal("expected doPostForm re-login failure")
	}

	// HTTP 500 error paths
	failMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected HTTP 500 error")
	}
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected ListTorrents error")
	}
	if _, err := dl.ListPeers(ctx, tors[0]); err == nil {
		t.Fatal("expected ListPeers error")
	}
	if _, err := dl.Stats(ctx); err == nil {
		t.Fatal("expected Stats error")
	}
	if err := dl.SetBanList(ctx, full, nil, nil); err == nil {
		t.Fatal("expected SetBanList error")
	}

	// Unreachable endpoint network error paths
	unreachDL, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"})
	if err := unreachDL.Login(ctx); err == nil {
		t.Fatal("expected network error on Login")
	}
	if _, err := unreachDL.ListTorrents(ctx); err == nil {
		t.Fatal("expected network error on ListTorrents")
	}
	if err := unreachDL.SetBanList(ctx, full, nil, nil); err == nil {
		t.Fatal("expected network error on SetBanList")
	}

	if _, err := New(config.DownloaderSettings{}); err == nil {
		t.Fatal("expected empty endpoint error")
	}
}

func TestQBittorrentTimeoutAndBadURL(t *testing.T) {
	ctx := context.Background()
	dl, err := New(config.DownloaderSettings{
		ID: "t1", Endpoint: "http://[::1]:namedport", TimeoutMillis: 1500, VerifySSL: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected Login bad URL error")
	}
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected doGet bad URL error")
	}
	if err := dl.SetBanList(ctx, nil, nil, nil); err == nil {
		t.Fatal("expected doPostForm bad URL error")
	}
}
