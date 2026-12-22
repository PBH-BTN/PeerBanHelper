package discovery

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"testing"
)

func TestDownloaderDiscoveryScan(t *testing.T) {
	qbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v2/app/webapiVersion" {
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer qbSrv.Close()

	trSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/transmission/rpc" {
			w.Header().Set("X-Transmission-Session-Id", "abc")
			w.WriteHeader(http.StatusConflict)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer trSrv.Close()

	delugeSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/json" {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer delugeSrv.Close()

	portOf := func(raw string) int {
		u, _ := url.Parse(raw)
		p, _ := strconv.Atoi(u.Port())
		return p
	}

	found := Scan(context.Background(), "", []int{portOf(qbSrv.URL), portOf(trSrv.URL), portOf(delugeSrv.URL)})
	if len(found) != 3 {
		t.Fatalf("expected 3 discovered downloaders, got %d: %+v", len(found), found)
	}
}
