package transmission

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestTransmissionClientFullFlow(t *testing.T) {
	ctx := context.Background()
	sent409 := false
	failMode := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		if r.Header.Get("X-Transmission-Session-Id") == "" && !sent409 {
			sent409 = true
			w.Header().Set("X-Transmission-Session-Id", "sess-123")
			w.WriteHeader(http.StatusConflict)
			return
		}
		var req map[string]any
		_ = json.NewDecoder(r.Body).Decode(&req)
		method, _ := req["method"].(string)
		switch method {
		case "session-get":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{"version": "4.0.5"}})
		case "torrent-get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"torrents": []map[string]any{
						{
							"id": 1, "hashString": "abc123", "name": "iso", "totalSize": 1000, "percentDone": 1.0,
							"rateUpload": 50, "rateDownload": 10, "isPrivate": false, "status": 6,
							"peers": []map[string]any{
								{"address": "203.0.113.5", "port": 51413, "clientName": "qB", "progress": 0.5, "rateToPeer": 10, "rateToClient": 20, "flagStr": "D"},
								{"address": "invalid.i2p", "port": 80},
							},
						},
					},
				},
			})
		case "session-set", "blocklist-update":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{}})
		case "session-stats":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"uploadSpeed": 10, "downloadSpeed": 20,
					"cumulative-stats": map[string]any{"uploadedBytes": 1000, "downloadedBytes": 2000},
				},
			})
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "tr1", Name: "TR", Type: "transmission", Endpoint: srv.URL, Username: "u", Password: "p"}, "http://pbh/blocklist")
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "tr1" || dl.Name() != "TR" || dl.Type() != "transmission" || dl.IgnorePrivate() {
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
	if err != nil || len(peers) != 1 {
		t.Fatalf("ListPeers: %+v err=%v", peers, err)
	}
	if err := dl.SetBanList(ctx, []netip.Prefix{netip.MustParsePrefix("203.0.113.5/32")}, nil, nil); err != nil {
		t.Fatalf("SetBanList: %v", err)
	}
	st, err := dl.Stats(ctx)
	if err != nil || st.TotalUploaded != 1000 || st.TotalDownloaded != 2000 {
		t.Fatalf("Stats: %+v err=%v", st, err)
	}

	failMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected error on 500")
	}
	if _, err := New(config.DownloaderSettings{}, ""); err == nil {
		t.Fatal("expected empty endpoint error")
	}
}
