package aria2next

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestAria2NextExtraPaths(t *testing.T) {
	ctx := context.Background()
	mode := "emptyhash"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch mode {
		case "emptyhash":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"id":     "1",
				"result": []map[string]any{{"gid": "g1", "infoHash": ""}},
			})
		case "badres":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": "1", "result": "not-array"})
		case "rpcerr":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": "1", "error": map[string]any{"code": 1, "message": "boom"}})
		case "badjson":
			_, _ = w.Write([]byte("{bad"))
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "a1", Endpoint: srv.URL, TimeoutMillis: 2000})
	if err != nil {
		t.Fatal(err)
	}
	tors, err := dl.ListTorrents(ctx)
	if err != nil || len(tors) != 0 {
		t.Fatalf("expected 0 torrents when infoHash empty, got %v err=%v", tors, err)
	}

	mode = "badres"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected ListTorrents decode error")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{ID: "g1"}); err == nil {
		t.Fatal("expected ListPeers decode error")
	}

	mode = "rpcerr"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected rpcerr on ListTorrents")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{ID: "g1"}); err == nil {
		t.Fatal("expected rpcerr on ListPeers")
	}

	mode = "badjson"
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected badjson error")
	}

	// Unreachable network error
	unreach, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"})
	if err := unreach.Login(ctx); err == nil {
		t.Fatal("expected network error")
	}
	badURL, _ := New(config.DownloaderSettings{ID: "b", Endpoint: "http://[::1]:namedport"})
	if err := badURL.Login(ctx); err == nil {
		t.Fatal("expected request build error")
	}
}
