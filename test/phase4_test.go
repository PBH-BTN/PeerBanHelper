package test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/aria2next"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/biglybt"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/bitcomet"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/deluge"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
)

func TestIPBlackRuleListSubscriptionAndFallback(t *testing.T) {
	failMode := false
	subSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failMode {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		_, _ = w.Write([]byte(`
# BTN-Collected-Rules sample
198.51.100.0/24 # subnet ban
203.0.113.99
PCDN-Node:192.0.2.10-192.0.2.20
`))
	}))
	defer subSrv.Close()

	m := rule.NewIPBlackRuleList(config.IPBlackRuleListConfig{
		Enabled:     true,
		BanDuration: "3600000",
		Rules: []config.IPRuleSubscriptionItem{
			{ID: "btn-1", Name: "BTN Rules", URL: subSrv.URL, Enabled: true},
		},
	}, time.Hour)

	count, errs := m.RefreshAll(context.Background())
	if len(errs) != 0 || count != 3 {
		t.Fatalf("expected 3 entries and 0 errs, got count=%d errs=%v", count, errs)
	}

	// Verify CIDR, single IP, and P2P range hits
	for _, ip := range []string{"198.51.100.42", "203.0.113.99", "192.0.2.15"} {
		res := m.Check(context.Background(), "dl", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr(ip)})
		if res.Action != domain.ActionBan {
			t.Errorf("expected BAN for %s, got %s", ip, res.Action)
		}
	}
	// Non-matching IP
	res := m.Check(context.Background(), "dl", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("192.0.2.25")})
	if res.Action != domain.ActionNoAction {
		t.Errorf("expected NO_ACTION for 192.0.2.25, got %s", res.Action)
	}

	// Verify failure preserves previously loaded rules!
	failMode = true
	count2, errs2 := m.RefreshAll(context.Background())
	if len(errs2) != 1 || count2 != 3 {
		t.Fatalf("expected 1 error and 3 preserved entries, got count=%d errs=%v", count2, errs2)
	}
	resAfterFail := m.Check(context.Background(), "dl", domain.Torrent{}, domain.Peer{Address: netip.MustParseAddr("198.51.100.42")})
	if resAfterFail.Action != domain.ActionBan {
		t.Errorf("expected preserved rule to still BAN 198.51.100.42")
	}
}

func TestBehavioralRules(t *testing.T) {
	ctx := context.Background()
	torrent := domain.Torrent{Hash: "t1", Size: 100_000_000, Progress: 0.5}

	// 1. MultiDialingBlocker (limit=2 -> 3rd IP in /24 triggers BAN)
	md := rule.NewMultiDialingBlocker(config.MultiDialingBlockerConfig{
		Enabled:          true,
		SubnetMaskLength: 24,
		TolerateNumIPs:   2,
		CacheLifespanSec: 3600,
	}, time.Hour)
	for i, ip := range []string{"203.0.113.1", "203.0.113.2", "203.0.113.3"} {
		res := md.Check(ctx, "dl", torrent, domain.Peer{Address: netip.MustParseAddr(ip)})
		if i < 2 && res.Action != domain.ActionNoAction {
			t.Fatalf("expected NO_ACTION for ip #%d, got %s", i+1, res.Action)
		}
		if i == 2 && res.Action != domain.ActionBan {
			t.Fatalf("expected BAN on 3rd distinct IP in subnet, got %s", res.Action)
		}
	}

	// 2. AutoRangeBan (3 active bans in 198.51.100.0/24 -> 4th IP triggers BAN)
	active := []netip.Prefix{
		netip.MustParsePrefix("198.51.100.1/32"),
		netip.MustParsePrefix("198.51.100.2/32"),
		netip.MustParsePrefix("198.51.100.3/32"),
	}
	arb := rule.NewAutoRangeBan(config.AutoRangeBanConfig{
		Enabled:    true,
		IPV4Prefix: 24,
		Threshold:  3,
	}, time.Hour, func() []netip.Prefix { return active })
	if res := arb.Check(ctx, "dl", torrent, domain.Peer{Address: netip.MustParseAddr("198.51.100.99")}); res.Action != domain.ActionBan {
		t.Fatalf("AutoRangeBan expected BAN, got %s", res.Action)
	}

	// 3. IdleConnectionDosProtection
	idle := rule.NewIdleConnectionDosProtection(config.IdleConnectionDosProtectionConfig{
		Enabled:                   true,
		MaxAllowedIdleTimeMillis:  1000,
		MinStatusChangeSpeedBytes: 1024,
		ProtectMode:               2,
	}, time.Minute)
	idlePeer := domain.Peer{Address: netip.MustParseAddr("203.0.113.88"), Progress: 0.2, UploadSpeed: 0, DownloadSpeed: 0}
	if res := idle.Check(ctx, "dl", torrent, idlePeer); res.Action != domain.ActionNoAction {
		t.Fatalf("first idle check should be NO_ACTION, got %s", res.Action)
	}
	time.Sleep(1100 * time.Millisecond)
	if res := idle.Check(ctx, "dl", torrent, idlePeer); res.Action != domain.ActionBan {
		t.Fatalf("second idle check after 1s should be BAN_FOR_DISCONNECT, got %s", res.Action)
	}

	// 4. AntiVampire
	av := rule.NewAntiVampire(config.AntiVampireConfig{Enabled: true, Presets: config.AntiVampirePresetsConfig{Xunlei: config.AntiVampirePresetToggle{Enabled: true}}}, time.Hour)
	if res := av.Check(ctx, "dl", torrent, domain.Peer{Address: netip.MustParseAddr("203.0.113.77"), PeerID: "-XL0018-abc"}); res.Action != domain.ActionBan {
		t.Fatalf("AntiVampire expected BAN for -XL0018, got %s", res.Action)
	}
}

func TestRemainingDownloaderAdapters(t *testing.T) {
	ctx := context.Background()
	banPrefix := []netip.Prefix{netip.MustParsePrefix("203.0.113.55/32")}

	// 1. Deluge
	delugeSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Method string `json:"method"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		switch req.Method {
		case "auth.login":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": true})
		case "peerbanhelperadapter.get_active_torrents_info":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": map[string]any{
					"hash1": map[string]any{
						"hash": "hash1", "name": "t-deluge", "total_size": 1000, "progress": 50.0,
						"peers": []map[string]any{{"ip": "203.0.113.5:51413", "client": "qB", "peer_id": "-qB"}},
					},
				},
			})
		case "peerbanhelperadapter.replace_blocklist":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": true})
		}
	}))
	defer delugeSrv.Close()
	dClient, err := deluge.New(config.DownloaderSettings{ID: "d1", Name: "Deluge", Type: "deluge", Endpoint: delugeSrv.URL, Password: "pw"})
	if err != nil {
		t.Fatalf("deluge.New: %v", err)
	}
	if err := dClient.Login(ctx); err != nil {
		t.Fatalf("deluge Login: %v", err)
	}
	dt, err := dClient.ListTorrents(ctx)
	if err != nil || len(dt) != 1 {
		t.Fatalf("deluge ListTorrents: err=%v len=%d", err, len(dt))
	}
	dp, err := dClient.ListPeers(ctx, dt[0])
	if err != nil || len(dp) != 1 || dp[0].Port != 51413 {
		t.Fatalf("deluge ListPeers: err=%v peers=%+v", err, dp)
	}
	if err := dClient.SetBanList(ctx, banPrefix, nil, nil); err != nil {
		t.Fatalf("deluge SetBanList: %v", err)
	}

	// 2. BiglyBT
	biglySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/metadata":
			_ = json.NewEncoder(w).Encode(map[string]any{"version": "2.1.0"})
		case strings.HasPrefix(r.URL.Path, "/v2/snapshot"):
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"torrent": map[string]any{"id": "b1", "infoHash": "hashb1", "name": "t-bigly", "size": 2000, "progress": 0.8},
					"peers":   []map[string]any{{"ip": "203.0.113.6", "port": 6881, "clientName": "Bigly"}},
				},
			})
		case r.URL.Path == "/v2/bans":
			w.WriteHeader(http.StatusOK)
		}
	}))
	defer biglySrv.Close()
	bClient, err := biglybt.New(config.DownloaderSettings{ID: "b1", Name: "BiglyBT", Type: "biglybt", Endpoint: biglySrv.URL, Password: "tok"})
	if err != nil {
		t.Fatalf("biglybt.New: %v", err)
	}
	if err := bClient.Login(ctx); err != nil {
		t.Fatalf("biglybt Login: %v", err)
	}
	bt, err := bClient.ListTorrents(ctx)
	if err != nil || len(bt) != 1 {
		t.Fatalf("biglybt ListTorrents: err=%v len=%d", err, len(bt))
	}
	bp, err := bClient.ListPeers(ctx, bt[0])
	if err != nil || len(bp) != 1 {
		t.Fatalf("biglybt ListPeers: err=%v len=%d", err, len(bp))
	}
	if err := bClient.SetBanList(ctx, banPrefix, nil, nil); err != nil {
		t.Fatalf("biglybt SetBanList: %v", err)
	}

	// 3. BitComet
	bcSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/webui/login":
			_, _ = w.Write([]byte(`{"error_code":"ok","invite_token":"inv-1","version":"2.20"}`))
		case "/api/task/peers/unban_peers":
			_, _ = w.Write([]byte(`{"error_code":"ok"}`))
		case "/api/statistics_list/get":
			_, _ = w.Write([]byte(`{"error_code":"ok","statistics":{"download_rate":100,"upload_rate":200}}`))
		case "/api/device_token/get":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "ok", "device_token": "bc-tok"})
		case "/api_v2/task_list/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"tasks": []map[string]any{{"task_id": 7, "infohash": "hashbc", "task_name": "t-bc", "total_size": 3000, "progress": 1.0}},
			})
		case "/api/task/peers/get":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"peers": []map[string]any{{"ip": "203.0.113.7", "remote_port": 9999, "client_type": "BC", "permillage": 500}},
			})
		case "/api/config/ipfilter/upload":
			_ = json.NewEncoder(w).Encode(map[string]any{"error_code": "ok"})
		}
	}))
	defer bcSrv.Close()
	bcClient, err := bitcomet.New(config.DownloaderSettings{ID: "bc1", Name: "BitComet", Type: "bitcomet", Endpoint: bcSrv.URL})
	if err != nil {
		t.Fatalf("bitcomet.New: %v", err)
	}
	if err := bcClient.Login(ctx); err != nil {
		t.Fatalf("bitcomet Login: %v", err)
	}
	bct, err := bcClient.ListTorrents(ctx)
	if err != nil || len(bct) != 1 {
		t.Fatalf("bitcomet ListTorrents: err=%v len=%d", err, len(bct))
	}
	bcp, err := bcClient.ListPeers(ctx, bct[0])
	if err != nil || len(bcp) != 1 || bcp[0].Progress != 0.5 {
		t.Fatalf("bitcomet ListPeers: err=%v peers=%+v", err, bcp)
	}
	if err := bcClient.SetBanList(ctx, banPrefix, nil, nil); err != nil {
		t.Fatalf("bitcomet SetBanList: %v", err)
	}

	// 4. Aria2Next
	ariaSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Method string `json:"method"`
		}
		_ = json.NewDecoder(r.Body).Decode(&req)
		switch req.Method {
		case "aria2.getVersion":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": map[string]any{"version": "1.37.0"}})
		case "aria2.tellActive":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": []map[string]any{{
					"gid": "gid1", "infoHash": "hasharia", "totalLength": "4000", "completedLength": "2000",
					"bittorrent": map[string]any{"info": map[string]any{"name": "t-aria"}},
				}},
			})
		case "aria2.getPeers":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"result": []map[string]any{{"ip": "203.0.113.8", "port": "6889", "peerId": "-AR1000"}},
			})
		case "aria2.setBtPeerBlocklist":
			_ = json.NewEncoder(w).Encode(map[string]any{"result": "OK"})
		}
	}))
	defer ariaSrv.Close()
	aClient, err := aria2next.New(config.DownloaderSettings{ID: "a1", Name: "Aria2Next", Type: "aria2next", Endpoint: ariaSrv.URL, Password: "sec"})
	if err != nil {
		t.Fatalf("aria2next.New: %v", err)
	}
	if err := aClient.Login(ctx); err != nil {
		t.Fatalf("aria2next Login: %v", err)
	}
	at, err := aClient.ListTorrents(ctx)
	if err != nil || len(at) != 1 || at[0].Progress != 0.5 {
		t.Fatalf("aria2next ListTorrents: err=%v torrents=%+v", err, at)
	}
	ap, err := aClient.ListPeers(ctx, at[0])
	if err != nil || len(ap) != 1 || ap[0].Port != 6889 {
		t.Fatalf("aria2next ListPeers: err=%v peers=%+v", err, ap)
	}
	if err := aClient.SetBanList(ctx, banPrefix, nil, nil); err != nil {
		t.Fatalf("aria2next SetBanList: %v", err)
	}
}
