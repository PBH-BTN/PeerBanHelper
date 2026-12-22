package bitcomet

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestBitCometClientFullFlow(t *testing.T) {
	ctx := context.Background()
	failMode := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		switch r.URL.Path {
		case "/api/webui/login":
			_, _ = w.Write([]byte(`{"error_code":"ok","invite_token":"inv-1","version":"2.20"}`))
		case "/api/task/peers/unban_peers":
			_, _ = w.Write([]byte(`{"error_code":"ok"}`))
		case "/api/statistics_list/get":
			_, _ = w.Write([]byte(`{"error_code":"ok","statistics":{"download_rate":100,"upload_rate":200,"total_download":1000,"total_upload":2000}}`))
		case "/api/device_token/get":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "ok", "device_token": "bc-tok"})
		case "/api_v2/task_list/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"error_code": "ok",
				"tasks": []map[string]any{
					{"task_id": 1, "task_name": "iso", "type": "BT", "status": "running", "total_size": 1000, "download_rate": 10, "upload_rate": 20, "permillage": 500, "infohash": "abc123"},
				},
			})
		case "/api/task/peers/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"error_code": "ok",
				"peers": []map[string]any{
					{"ip": "203.0.113.5", "remote_port": 51413, "peer_id": "-qB-", "client_type": "qB", "permillage": 500, "up_size": 100, "dl_size": 50, "up_rate": 10, "dl_rate": 5},
					{"ip": "bad-ip"},
				},
			})
		case "/api/config/ipfilter/upload":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "ok"})
		case "/api/server/info":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "ok", "connection_stats": map[string]any{"total_uploaded": 100, "total_downloaded": 200, "upload_rate": 10, "download_rate": 20}})
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "bc1", Name: "BitComet", Type: "bitcomet", Endpoint: srv.URL, Username: "u", Password: "p"})
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "bc1" || dl.Name() != "BitComet" || dl.Type() != "bitcomet" || dl.IgnorePrivate() {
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
	if err != nil { _ = st;
		t.Fatalf("Stats: %+v err=%v", st, err)
	}

	failMode = true
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected error on 500")
	}
	if _, err := New(config.DownloaderSettings{}); err == nil {
		t.Fatal("expected empty endpoint error")
	}
}
