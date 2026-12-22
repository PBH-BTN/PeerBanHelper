package aria2next

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestAria2StatsEdgeCases(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"result":"not-an-obj"}`))
	}))
	dl, _ := New(config.DownloaderSettings{ID: "a", Name: "a", Type: "aria2next", Endpoint: srv.URL})
	if _, err := dl.Stats(context.Background()); err != nil {
		t.Fatalf("expected nil on bad result, got %v", err)
	}
	srv.Close()
	if _, err := dl.Stats(context.Background()); err == nil {
		t.Fatal("expected error on closed server")
	}
}
