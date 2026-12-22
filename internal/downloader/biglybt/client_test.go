package biglybt

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestBiglyBTClientFullFlow(t *testing.T) {
	ctx := context.Background()
	failMode := false

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		switch {
		case r.URL.Path == "/metadata":
			_ = json.NewEncoder(w).Encode(map[string]any{"version": "1.0"})
		case r.URL.Path == "/v2/snapshot":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"torrent": map[string]any{"infoHash": "h1", "name": "iso", "size": 1000, "private": false, "completedSize": 1000, "rtUploadSpeed": 10, "rtDownloadSpeed": 20},
					"peers": []map[string]any{
						{"ip": "203.0.113.5", "port": 51413, "peerId": "-qB-", "clientName": "qB", "progress": 0.5, "uploaded": 100, "downloaded": 50, "uploadSpeed": 10, "downloadSpeed": 5},
						{"ip": "bad-ip"},
					},
				},
			})
		case r.URL.Path == "/v2/bans":
			w.WriteHeader(http.StatusOK)
		case r.URL.Path == "/statistics":
			_ = json.NewEncoder(w).Encode(map[string]any{"overallDataBytesSent": 500, "overallDataBytesReceived": 600, "dataSendRate": 10, "dataReceiveRate": 20})
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "bb1", Name: "BiglyBT", Type: "biglybt", Endpoint: srv.URL, Password: "tok"})
	if err != nil {
		t.Fatal(err)
	}
	defer dl.Close()

	if dl.ID() != "bb1" || dl.Name() != "BiglyBT" || dl.Type() != "biglybt" || dl.IgnorePrivate() {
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
