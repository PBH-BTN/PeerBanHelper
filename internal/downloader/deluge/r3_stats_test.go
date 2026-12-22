package deluge

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestDelugeStatsEdgeCases(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"result":"not-a-map","error":null}`))
	}))
	dl, _ := New(config.DownloaderSettings{ID: "d", Name: "d", Type: "deluge", Endpoint: srv.URL})
	if _, err := dl.Stats(context.Background()); err != nil {
		t.Fatalf("expected nil on non-map result, got %v", err)
	}
	srv.Close()
	if _, err := dl.Stats(context.Background()); err == nil {
		t.Fatal("expected error on closed server")
	}
}
