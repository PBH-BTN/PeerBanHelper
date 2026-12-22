package bitcomet

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

func TestBitCometRound3ProtocolParity(t *testing.T) {
	// 1. Version check helper
	if !isSupportedBitCometVersion("2.18") || !isSupportedBitCometVersion("v2.23.1") {
		t.Fatal("expected 2.18..2.23 to be supported")
	}
	if isSupportedBitCometVersion("2.24") || isSupportedBitCometVersion("3.0") || isSupportedBitCometVersion("2.17") {
		t.Fatal("expected out-of-range versions to be rejected")
	}
	if !isSupportedBitCometVersion("custom") || !isSupportedBitCometVersion("x.y") {
		t.Fatal("expected non-semver strings to default true")
	}

	// 2. Login error paths: PASSWORD_ERROR, unsupported version, device_token error
	mode := "pwd"
	var unbannedIPs []string
	var uploadImportType, uploadDataType string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/webui/login":
			switch mode {
			case "pwd":
				_, _ = w.Write([]byte(`{"error_code":"PASSWORD_ERROR"}`))
			case "other_err":
				_, _ = w.Write([]byte(`{"error_code":"UNKNOWN_ERR"}`))
			case "bad_ver":
				_, _ = w.Write([]byte(`{"error_code":"ok","invite_token":"inv","version":"2.24.0"}`))
			default:
				_, _ = w.Write([]byte(`{"error_code":"ok","invite_token":"inv","version":"2.20.0"}`))
			}
		case "/api/device_token/get":
			if mode == "tok_err" {
				_, _ = w.Write([]byte(`{"error_code":"TOKEN_FAILED"}`))
				return
			}
			_, _ = w.Write([]byte(`{"error_code":"ok","device_token":"dev-tok-1"}`))
		case "/api/task/peers/unban_peers":
			var body struct {
				IPList []string `json:"ip_list"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			unbannedIPs = body.IPList
			_, _ = w.Write([]byte(`{"error_code":"ok"}`))
		case "/api/config/ipfilter/upload":
			var body struct {
				ImportType string `json:"import_type"`
				DataType   string `json:"data_type"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			uploadImportType = body.ImportType
			uploadDataType = body.DataType
			_, _ = w.Write([]byte(`{"error_code":"ok"}`))
		case "/api/statistics_list/get":
			if mode == "bad_stats" {
				_, _ = w.Write([]byte(`not-json`))
				return
			}
			_, _ = w.Write([]byte(`{"error_code":"ok","statistics":{"download_rate":12,"upload_rate":34,"total_download":56,"total_upload":78}}`))
		}
	}))
	defer srv.Close()

	dl, err := New(config.DownloaderSettings{
		Name:     "bc-test",
		Type:     "bitcomet",
		Endpoint: srv.URL,
		Username: "admin",
		Password: "secret",
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	ctx := context.Background()

	for _, m := range []string{"pwd", "other_err", "bad_ver", "tok_err"} {
		mode = m
		if err := dl.Login(ctx); err == nil {
			t.Fatalf("expected Login error for mode=%s", m)
		}
	}

	mode = "ok"
	if err := dl.Login(ctx); err != nil {
		t.Fatalf("Login ok failed: %v", err)
	}

	// SetBanList with both removed peers (TASK_UNBAN_PEERS) and CIDR + single IP
	err = dl.SetBanList(ctx,
		[]netip.Prefix{netip.MustParsePrefix("198.51.100.1/32"), netip.MustParsePrefix("203.0.113.0/24")},
		nil,
		[]domain.BanMetadata{{Peer: domain.PeerSummary{Address: domain.PeerAddressRef{IP: "192.0.2.9"}}}},
	)
	if err != nil {
		t.Fatalf("SetBanList: %v", err)
	}
	if len(unbannedIPs) != 1 || unbannedIPs[0] != "192.0.2.9" {
		t.Fatalf("expected unban of 192.0.2.9, got %v", unbannedIPs)
	}
	if uploadImportType != "replace" || uploadDataType != "data_file" {
		t.Fatalf("unexpected upload payload: import_type=%s data_type=%s", uploadImportType, uploadDataType)
	}

	stats, err := dl.Stats(ctx)
	if err != nil || stats.DownloadSpeed != 12 || stats.UploadSpeed != 34 {
		t.Fatalf("unexpected stats: %+v err=%v", stats, err)
	}
	mode = "bad_stats"
	if _, err := dl.Stats(ctx); err != nil {
		t.Fatalf("expected bad_stats JSON decode to return nil err, got %v", err)
	}

	// EncryptCredential sanity
	enc, err := EncryptCredential(`{"username":"u","password":"p"}`, "cid-1")
	if err != nil || !strings.HasPrefix(enc, "Aw") {
		t.Fatalf("unexpected encrypted credential prefix: %q err=%v", enc, err)
	}
}
