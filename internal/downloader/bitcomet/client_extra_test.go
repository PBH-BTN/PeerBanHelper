package bitcomet

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBitCometExtraPaths(t *testing.T) {
	ctx := context.Background()
	mode := "loginerr"

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch mode {
		case "loginerr":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "INVALID_CREDENTIALS"})
		case "badjson":
			_, _ = w.Write([]byte("{bad"))
		case "http500":
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{ID: "bc1", Endpoint: srv.URL, TimeoutMillis: 2000})
	if err != nil {
		t.Fatal(err)
	}

	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected login error on INVALID_CREDENTIALS")
	}

	mode = "badjson"
	if err := dl.Login(ctx); err == nil {
		t.Fatal("expected badjson on Login")
	}
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected badjson on ListTorrents")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{ID: "1"}); err == nil {
		t.Fatal("expected badjson on ListPeers")
	}

	mode = "http500"
	if _, err := dl.ListTorrents(ctx); err == nil {
		t.Fatal("expected http500 on ListTorrents")
	}
	if _, err := dl.ListPeers(ctx, domain.Torrent{ID: "1"}); err == nil {
		t.Fatal("expected http500 on ListPeers")
	}

	// Network error & invalid URL
	unreach, _ := New(config.DownloaderSettings{ID: "u", Endpoint: "http://127.0.0.1:1"})
	if err := unreach.Login(ctx); err == nil {
		t.Fatal("expected network error")
	}
	badURL, _ := New(config.DownloaderSettings{ID: "b", Endpoint: "http://[::1]:namedport"})
	if err := badURL.Login(ctx); err == nil {
		t.Fatal("expected request build error")
	}
}
