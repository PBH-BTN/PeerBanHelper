package aria2next

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestAria2NextClientFullFlow(t *testing.T) {
	ctx := context.Background()
	failMode := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		var req struct {
			ID     string `json:"id"`
			Method string `json:"method"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		switch req.Method {
		case "aria2.getVersion":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": map[string]any{"version": "1.37.0"}})
		case "aria2.tellActive":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": req.ID,
				"result": []map[string]any{
					{
						"gid": "g1", "infoHash": "h1", "totalLength": "1000", "completedLength": "500",
						"uploadSpeed": "10", "downloadSpeed": "20", "status": "active",
						"bittorrent": map[string]any{"info": map[string]any{"name": "iso"}},
					},
				},
			})
		case "aria2.getPeers":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id": req.ID,
				"result": []map[string]any{
					{"ip": "203.0.113.5", "port": "51413", "peerId": "2d7142353030302d", "uploadSpeed": "10", "downloadSpeed": "20", "bitfield": "ff"},
					{"ip": "bad-ip", "port": "80"},
				},
			})
		case "aria2.setBtPeerBlocklist":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": "OK"})
		case "aria2.getGlobalStat":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": req.ID, "result": map[string]any{"uploadSpeed": "10", "downloadSpeed": "20", "numActive": "1"}})
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "a1", Name: "Aria2", Type: "aria2next", Endpoint: srv.URL, Password: "sec"})
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "a1" || dl.Name() != "Aria2" || dl.Type() != "aria2next" || dl.IgnorePrivate() {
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
