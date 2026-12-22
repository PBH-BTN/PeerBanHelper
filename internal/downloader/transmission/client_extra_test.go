package transmission

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestTransmissionErrorAndEdgePaths(t *testing.T) {
	ctx := context.Background()
	mode := "stopped"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch mode {
		case "stopped":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": "success",
				"arguments": map[string]any{
					"torrents": []map[string]any{
						{"id": 1, "hashString": "h-stop", "status": 0},
					},
				},
			})
		case "empty":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": map[string]any{"torrents": []any{}}})
		case "badargs":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "success", "arguments": "not-an-object"})
		case "rpcfail":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "permission denied"})
		case "badjson":
			_, _ = w.Write([]byte("{bad"))
		case "always409":
			w.Header().Set("X-Transmission-Session-Id", "sid-loop")
			w.WriteHeader(http.StatusConflict)
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "tr", Endpoint: srv.URL, Username: "u", Password: "p"}, "")
	if err != nil {
		t.Fatal(err)
	}

	// Stopped torrent skipped
	tors, err := dl.ListTorrents(ctx)
	if err != nil || len(tors) != 0 {
		t.Fatalf("expected 0 active torrents, got %v err=%v", tors, err)
	}
	// Empty blockURL SetBanList is a no-op
	if err := dl.SetBanList(ctx, nil, nil, nil); err != nil {
		t.Fatalf("empty blockURL SetBanList: %v", err)
	}

	// Empty torrents in ListPeers
	mode = "empty"
	if peers, err := dl.ListPeers(ctx, domain.Torrent{Hash: "h1"}); err != nil || peers != nil {
		t.Fatalf("expected nil peers, got %v err=%v", peers, err)
	}

	// Bad arguments JSON decode
	mode = "badargs"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected ListTorrents decode error")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{Hash: "h1"}); err == nil {
		t.Fatal("expected ListPeers decode error")
	}
	if _, err := dl.Stats(ctx); err == nil {
		t.Fatal("expected Stats decode error")
	}

	// Non-success RPC result
	mode = "rpcfail"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected rpcfail error")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{Hash: "h1"}); err == nil {
		t.Fatal("expected rpcfail error on ListPeers")
	}
	if _, err := dl.Stats(ctx); err == nil {
		t.Fatal("expected rpcfail error on Stats")
	}
	dlWithBlock, _ := New(config.DownloaderSettings{ID: "tr2", Endpoint: srv.URL}, "http://127.0.0.1/bl")
	if err := dlWithBlock.SetBanList(ctx, nil, nil, nil); err == nil {
		t.Fatal("expected SetBanList error on rpcfail")
	}

	// Bad JSON
	mode = "badjson"
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected badjson error")
	}

	// Always 409 handshake failure
	mode = "always409"
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected 409 handshake error")
	}

	// Unreachable network error
	unreach, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"}, "")
	if err := unreach.Login(ctx); err == nil {
		t.Fatal("expected network error")
	}
}

func TestTransmissionTimeoutAndBadURL(t *testing.T) {
	dl, err := New(config.DownloaderSettings{
		ID: "t2", Endpoint: "http://[::1]:namedport", TimeoutMillis: 1500, VerifySSL: true,
	}, "")
	if err != nil {
		t.Fatal(err)
	}
	if err := dl.Login(context.Background()); err == nil {
		t.Fatal("expected bad URL error")
	}
}
