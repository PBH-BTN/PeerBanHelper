package biglybt

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBiglyBTExtraPaths(t *testing.T) {
	ctx := context.Background()
	mode := "ok"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if mode == "badjson" {
			_, _ = w.Write([]byte("{bad"))
			return
		}
		if mode == "fail" {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		_ = json.NewEncoder(w).Encode([]map[string]any{
			{"torrent": map[string]any{"id": "tid1", "infoHash": "", "name": "t1"}, "peers": []any{}},
		})
	}))
	defer srv.Close()

	// Custom TimeoutMillis + Username fallback as token
	dl, err := New(config.DownloaderSettings{
		ID: "b1", Endpoint: srv.URL, Username: "tok-user", TimeoutMillis: 2000,
	})
	if err != nil {
		t.Fatal(err)
	}
	tors, err := dl.ListTorrents(ctx)
	if err != nil || len(tors) != 1 || tors[0].Hash != "tid1" {
		t.Fatalf("expected fallback hash tid1, got %+v err=%v", tors, err)
	}
	// Missing torrent in ListPeers returns nil, nil (skips non-matching entry)
	if peers, err := dl.ListPeers(ctx, domain.Torrent{ID: "other", Hash: "other"}); err != nil || peers != nil {
		t.Fatalf("expected nil peers for non-matching torrent, got %v err=%v", peers, err)
	}

	mode = "badjson"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected decode error")
	}
	if _, err := dl.ListPeers(ctx, tors[0]); err == nil {
		t.Fatal("expected decode error on ListPeers")
	}

	mode = "fail"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected HTTP 500 error")
	}

	// Network error & invalid URL
	unreach, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"})
	if _, err := unreach.ListTorrents(ctx); err == nil {
		t.Fatal("expected network error")
	}
	badURL, _ := New(config.DownloaderSettings{ID: "b", Endpoint: "http://[::1]:namedport"})
	if _, err := badURL.ListTorrents(ctx); err == nil {
		t.Fatal("expected request build error")
	}
}
