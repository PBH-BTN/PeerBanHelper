package qbittorrent

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestQBittorrentEEShadowBan(t *testing.T) {
	var hitShadowInc, hitShadowFull bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v2/auth/login":
			_, _ = w.Write([]byte("Ok."))
		case "/api/v2/transfer/shadowbanPeers":
			_ = r.ParseForm()
			if strings.Contains(r.Form.Get("peers"), "198.51.100.5:51413") {
				hitShadowInc = true
			}
		case "/api/v2/app/setPreferences":
			_ = r.ParseForm()
			if strings.Contains(r.Form.Get("json"), "shadow_banned_IPs") {
				hitShadowFull = true
			}
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{
		ID:           "qbee",
		Name:         "qB-EE",
		Type:         "qbittorrentee",
		Endpoint:     srv.URL,
		IncrementBan: true,
		UseShadowBan: true,
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	ctx := context.Background()
	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login: %v", err)
	}
	p1 := netip.MustParsePrefix("198.51.100.5/32")
	meta := domain.BanMetadata{Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "198.51.100.5", Port: 51413}}}
	if err := dl.SetBanList(ctx, []netip.Prefix{p1}, []domain.BanMetadata{meta}, nil); err != nil {
		t.Fatalf("SetBanList inc: %v", err)
	}
	if !hitShadowInc {
		t.Fatal("expected /api/v2/transfer/shadowbanPeers to be called")
	}
	pNet := netip.MustParsePrefix("198.51.100.0/24")
	if err := dl.SetBanList(ctx, []netip.Prefix{pNet}, nil, []domain.BanMetadata{meta}); err != nil {
		t.Fatalf("SetBanList full: %v", err)
	}
	if !hitShadowFull {
		t.Fatal("expected shadow_banned_IPs in app/setPreferences")
	}
}
