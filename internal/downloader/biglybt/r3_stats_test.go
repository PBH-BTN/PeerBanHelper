package biglybt

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestBiglyBTStatsEdgeCases(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`not-json`))
	}))
	dl, _ := New(config.DownloaderSettings{ID: "b", Name: "b", Type: "biglybt", Endpoint: srv.URL})
	if _, err := dl.Stats(context.Background()); err != nil {
		t.Fatalf("expected nil on bad json, got %v", err)
	}
	srv.Close()
	if _, err := dl.Stats(context.Background()); err == nil {
		t.Fatal("expected error on closed server")
	}
}
