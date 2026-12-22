package web

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/nat"
	"github.com/PBH-BTN/peerbanhelper-go/internal/lab"
	"github.com/PBH-BTN/peerbanhelper-go/internal/plus"
	"github.com/PBH-BTN/peerbanhelper-go/internal/pow"
	"github.com/PBH-BTN/peerbanhelper-go/internal/task"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

// StdResp matches PeerBanHelper's Java record StdResp(boolean success, @Nullable String message, @Nullable Object data).
type StdResp struct {
	Success bool    `json:"success"`
	Message *string `json:"message"`
	Data    any     `json:"data"`
}

func okResp(data any) StdResp {
	return StdResp{Success: true, Message: nil, Data: data}
}

func okMsgResp(msg string, data any) StdResp {
	return StdResp{Success: true, Message: &msg, Data: data}
}

func errResp(msg string) StdResp {
	return StdResp{Success: false, Message: &msg, Data: nil}
}

type LogEntry struct {
	Time    int64  `json:"time"`
	Level   string `json:"level"`
	Content string `json:"content"`
}

type LogBroker struct {
	mu      sync.RWMutex
	history []LogEntry
	maxHist int
	subs    map[chan LogEntry]struct{}
}

func NewLogBroker(maxHist int) *LogBroker {
	if maxHist <= 0 {
		maxHist = 200
	}
	return &LogBroker{
		maxHist: maxHist,
		subs:    make(map[chan LogEntry]struct{}),
	}
}

func (b *LogBroker) Publish(level, content string) {
	entry := LogEntry{
		Time:    time.Now().UnixMilli(),
		Level:   level,
		Content: content,
	}
	b.mu.Lock()
	b.history = append(b.history, entry)
	if len(b.history) > b.maxHist {
		b.history = b.history[len(b.history)-b.maxHist:]
	}
	for ch := range b.subs {
		select {
		case ch <- entry:
		default:
		}
	}
	b.mu.Unlock()
}

func (b *LogBroker) History() []LogEntry {
	b.mu.RLock()
	defer b.mu.RUnlock()
	out := make([]LogEntry, len(b.history))
	copy(out, b.history)
	return out
}

func (b *LogBroker) Subscribe() (chan LogEntry, func()) {
	ch := make(chan LogEntry, 64)
	b.mu.Lock()
	b.subs[ch] = struct{}{}
	b.mu.Unlock()
	return ch, func() {
		b.mu.Lock()
		delete(b.subs, ch)
		close(ch)
		b.mu.Unlock()
	}
}

type OptionalServices struct {
	BTN        *btn.Client
	Push       *push.Dispatcher
	NAT        *nat.Manager
	Plus       *plus.Manager
	Lab        *lab.Laboratory
	Tasks      *task.Manager
	IPDB       *ipdb.Manager
	IPSubRule  *rule.IPBlackRuleList
	Profile    *config.ProfileConfig
	OnReload   func() error
	OnShutdown func()
	WebUIDir   string
}

type Server struct {
	cfg       *config.MainConfig
	cfgDir    string
	dlManager *downloader.Manager
	engine    *banpipeline.Engine
	store     *storage.Store
	logs      *LogBroker
	opt       OptionalServices
	startedAt     time.Time
	mux           *http.ServeMux
	mu            sync.RWMutex
	globalPaused  bool
	autoStunCfg   map[string]any
	powChallenges map[string]*pow.Server
	btnComments   []map[string]any
}

func NewServer(
	cfg *config.MainConfig,
	cfgDir string,
	dlManager *downloader.Manager,
	engine *banpipeline.Engine,
	store *storage.Store,
	logs *LogBroker,
	opts ...OptionalServices,
) *Server {
	var opt OptionalServices
	if len(opts) > 0 {
		opt = opts[0]
	}
	s := &Server{
		cfg:       cfg,
		cfgDir:    cfgDir,
		dlManager: dlManager,
		engine:    engine,
		store:     store,
		logs:      logs,
		opt:       opt,
		startedAt:     time.Now(),
		mux:           http.NewServeMux(),
		autoStunCfg:   map[string]any{"enabled": false, "useFriendlyLoopbackMapping": true},
		powChallenges: make(map[string]*pow.Server),
	}
	if s.opt.Lab == nil {
		s.opt.Lab = lab.NewLaboratory("pbh-go", true)
	}
	if s.opt.Tasks == nil {
		s.opt.Tasks = task.NewManager()
	}
	s.registerRoutes()
	return s
}

func (s *Server) Handler() http.Handler {
	return s.corsMiddleware(s.mux)
}

func (s *Server) registerRoutes() {
	s.mux.HandleFunc("GET /api/metadata/manifest", s.handleManifest)
	s.mux.HandleFunc("POST /api/auth/login", s.handleLogin)
	s.mux.HandleFunc("POST /api/auth/logout", s.handleLogout)
	s.mux.HandleFunc("POST /api/oobe/init", s.handleOOBEInit)
	s.mux.HandleFunc("GET /blocklist/p2p-plain-format", s.handleBlocklistPlain)

	s.mux.Handle("GET /api/general/status", s.requireAuth(http.HandlerFunc(s.handleStatus)))
	s.mux.Handle("GET /api/downloaders", s.requireAuth(http.HandlerFunc(s.handleListDownloaders)))
	s.mux.Handle("PUT /api/downloaders", s.requireAuth(http.HandlerFunc(s.handlePutDownloader)))
	s.mux.Handle("DELETE /api/downloaders/{downloaderId}", s.requireAuth(http.HandlerFunc(s.handleDeleteDownloader)))
	s.mux.Handle("POST /api/downloaders/test", s.requireAuth(http.HandlerFunc(s.handleTestDownloader)))

	s.mux.Handle("GET /api/bans", s.requireAuth(http.HandlerFunc(s.handleListBans)))
	s.mux.Handle("PUT /api/bans", s.requireAuth(http.HandlerFunc(s.handleManualBan)))
	s.mux.Handle("DELETE /api/bans", s.requireAuth(http.HandlerFunc(s.handleManualUnban)))
	s.mux.Handle("GET /api/bans/logs", s.requireAuth(http.HandlerFunc(s.handleBanLogs)))
	s.mux.Handle("GET /api/bans/ranks", s.requireAuth(http.HandlerFunc(s.handleBanRanks)))

	s.mux.Handle("GET /api/alerts", s.requireAuth(http.HandlerFunc(s.handleListAlerts)))
	s.mux.Handle("PATCH /api/alert/{id}/dismiss", s.requireAuth(http.HandlerFunc(s.handleDismissAlert)))
	s.mux.Handle("POST /api/alert/dismissAll", s.requireAuth(http.HandlerFunc(s.handleDismissAllAlerts)))

	s.mux.Handle("GET /api/statistic/counter", s.requireAuth(http.HandlerFunc(s.handleCounter)))
	s.mux.Handle("GET /api/statistic/analysis/banTrends", s.requireAuth(http.HandlerFunc(s.handleBanTrends)))
	s.mux.Handle("GET /api/chart/traffic", s.requireAuth(http.HandlerFunc(s.handleTrafficChart)))

	s.mux.Handle("GET /api/modules/btn", s.requireAuth(http.HandlerFunc(s.handleBTNStatus)))
	s.mux.Handle("GET /api/plus/status", s.requireAuth(http.HandlerFunc(s.handlePlusStatus)))
	s.mux.Handle("GET /api/autostun/status", s.requireAuth(http.HandlerFunc(s.handleAutoSTUNStatus)))
	s.mux.Handle("POST /api/push/test", s.requireAuth(http.HandlerFunc(s.handlePushTest)))

	s.mux.Handle("GET /api/logs/history", s.requireAuth(http.HandlerFunc(s.handleLogsHistory)))
	s.mux.Handle("GET /api/logs/live", s.requireAuth(http.HandlerFunc(s.handleLogsLive)))

	s.registerExtendedRoutes()
	s.mux.Handle("/", spaHandler(s.opt.WebUIDir))
}

func (s *Server) corsMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if s.cfg.Server.AllowCORS {
			w.Header().Set("Access-Control-Allow-Origin", "*")
			w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept-Language")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")
			if r.Method == http.MethodOptions {
				w.WriteHeader(http.StatusNoContent)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) requireOOBEOrAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.mu.RLock()
		expected := s.cfg.Server.Token
		s.mu.RUnlock()
		if expected != "" && extractToken(r) != expected {
			writeJSON(w, http.StatusForbidden, errResp("Operation failed, you are not logged in"))
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) requireAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.mu.RLock()
		expected := s.cfg.Server.Token
		s.mu.RUnlock()

		if expected == "" {
			writeJSON(w, http.StatusForbidden, errResp("OOBE initialization required"))
			return
		}
		if !constantTimeTokenEq(extractToken(r), expected) {
			writeJSON(w, http.StatusForbidden, errResp("Operation failed, you are not logged in"))
			return
		}
		next.ServeHTTP(w, r)
	})
}

func extractToken(r *http.Request) string {
	auth := r.Header.Get("Authorization")
	if strings.HasPrefix(auth, "Bearer ") {
		return strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	}
	if q := r.URL.Query().Get("token"); q != "" {
		return q
	}
	if c, err := r.Cookie("pbh_token"); err == nil {
		return c.Value
	}
	return ""
}

func (s *Server) handleManifest(w http.ResponseWriter, _ *http.Request) {
	s.mu.RLock()
	needInit := s.cfg.Server.Token == ""
	s.mu.RUnlock()
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"analytics":      false,
		"installationId": "peerbanhelper-go",
		"needInit":       needInit,
		"version": map[string]any{
			"version": "9.7.2-go",
			"os":      runtime.GOOS,
			"arch":    runtime.GOARCH,
			"runtime": runtime.Version(),
			"branch":  "go-migration",
		},
		"modules": []map[string]string{
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.IPBlackList", "configName": "ip-address-blocker"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.PeerIdBlacklist", "configName": "peer-id-blacklist"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.ClientNameBlacklist", "configName": "client-name-blacklist"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.ExpressionRule", "configName": "expression-engine"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.ProgressCheatBlocker", "configName": "progress-cheat-blocker"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.MultiDialingBlocker", "configName": "multi-dialing-blocker"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.AutoRangeBan", "configName": "auto-range-ban"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.BtnNetworkOnline", "configName": "btn"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.IPBlackRuleList", "configName": "ip-address-blocker-rules"},
			{"className": "com.ghostchu.peerbanhelper.module.impl.rule.AntiVampire", "configName": "anti-vampire"},
		},
	}))
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Token string `json:"token"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("Invalid JSON body"))
		return
	}
	s.mu.RLock()
	expected := s.cfg.Server.Token
	s.mu.RUnlock()
	if expected == "" || !constantTimeTokenEq(body.Token, expected) {
		writeJSON(w, http.StatusUnauthorized, errResp("Invalid token"))
		return
	}
	http.SetCookie(w, &http.Cookie{
		Name:     "pbh_token",
		Value:    expected,
		Path:     "/",
		MaxAge:   86400 * 30,
		HttpOnly: true,
		Secure:   r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https"),
		SameSite: http.SameSiteLaxMode,
	})
	writeJSON(w, http.StatusOK, okMsgResp("Login successful", nil))
}

func (s *Server) handleLogout(w http.ResponseWriter, _ *http.Request) {
	http.SetCookie(w, &http.Cookie{
		Name:   "pbh_token",
		Value:  "",
		Path:   "/",
		MaxAge: -1,
	})
	writeJSON(w, http.StatusOK, okMsgResp("Logged out", nil))
}

func (s *Server) handleOOBEInit(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	if s.cfg.Server.Token != "" {
		s.mu.Unlock()
		writeJSON(w, http.StatusForbidden, errResp("Already initialized"))
		return
	}
	var body struct {
		Token string `json:"token"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Token) == "" {
		s.mu.Unlock()
		writeJSON(w, http.StatusBadRequest, errResp("Token is required"))
		return
	}
	tok := strings.TrimSpace(body.Token)
	s.cfg.Server.Token = tok
	s.mu.Unlock()
	s.persistTokenToConfig(tok)
	writeJSON(w, http.StatusOK, okMsgResp("Initialized", nil))
}

func (s *Server) handleStatus(w http.ResponseWriter, _ *http.Request) {
	var mem runtime.MemStats
	runtime.ReadMemStats(&mem)
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"runtime": map[string]any{
			"goVersion":  runtime.Version(),
			"goroutines": runtime.NumGoroutine(),
			"allocBytes": mem.Alloc,
			"sysBytes":   mem.Sys,
			"uptimeSec":  int64(time.Since(s.startedAt).Seconds()),
		},
		"metrics":     s.engine.Metrics(),
		"downloaders": s.dlManager.Statuses(),
	}))
}

func (s *Server) handleListDownloaders(w http.ResponseWriter, _ *http.Request) {
	cfgs := s.dlManager.Configs()
	items := make([]map[string]any, 0, len(cfgs))
	for _, c := range cfgs {
		items = append(items, map[string]any{
			"id":       c.ID,
			"name":     c.Name,
			"endpoint": c.Endpoint,
			"type":     c.Type,
			"paused":   c.Paused,
		})
	}
	writeJSON(w, http.StatusOK, okResp(items))
}

func (s *Server) handlePutDownloader(w http.ResponseWriter, r *http.Request) {
	var cfg config.DownloaderSettings
	if err := json.NewDecoder(r.Body).Decode(&cfg); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	if err := s.dlManager.Add(cfg); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okMsgResp("Downloader saved", nil))
}

func (s *Server) handleDeleteDownloader(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("downloaderId")
	if !s.dlManager.Remove(id) {
		writeJSON(w, http.StatusNotFound, errResp("Downloader not found"))
		return
	}
	writeJSON(w, http.StatusOK, okMsgResp("Downloader removed", nil))
}

func (s *Server) handleTestDownloader(w http.ResponseWriter, r *http.Request) {
	var cfg config.DownloaderSettings
	if err := json.NewDecoder(r.Body).Decode(&cfg); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	if dl, ok := s.dlManager.Get(cfg.ID); ok {
		ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
		defer cancel()
		if err := dl.Login(ctx); err != nil {
			writeJSON(w, http.StatusOK, errResp(err.Error()))
			return
		}
		writeJSON(w, http.StatusOK, okMsgResp("Connection OK", nil))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()
	if err := s.dlManager.TestConfig(ctx, cfg); err != nil {
		writeJSON(w, http.StatusOK, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okMsgResp("Connection OK", nil))
}

func (s *Server) handleListBans(w http.ResponseWriter, r *http.Request) {
	page, _ := strconv.Atoi(r.URL.Query().Get("page"))
	pageSize, _ := strconv.Atoi(r.URL.Query().Get("pageSize"))
	if pageSize <= 0 {
		pageSize, _ = strconv.Atoi(r.URL.Query().Get("limit"))
	}
	if page <= 0 {
		page = 1
	}
	if pageSize <= 0 {
		pageSize = 10
	}

	fullMap, prefixes := s.engine.BanList().Snapshot()
	total := len(prefixes)
	start := (page - 1) * pageSize
	if start > total {
		start = total
	}
	end := start + pageSize
	if end > total {
		end = total
	}

	results := make([]map[string]any, 0, end-start)
	for _, p := range prefixes[start:end] {
		results = append(results, map[string]any{
			"address":     p.Addr().String(),
			"banMetadata": fullMap[p],
		})
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"page":    page,
		"size":    pageSize,
		"total":   total,
		"results": results,
	}))
}

func (s *Server) handleManualBan(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Addresses []string `json:"addresses"`
		Reason    string   `json:"reason"`
		Duration  int64    `json:"duration"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	dur := time.Duration(body.Duration) * time.Millisecond
	for _, addr := range body.Addresses {
		if err := s.engine.ManualBan(r.Context(), addr, body.Reason, dur); err != nil {
			writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Banned", nil))
}

func (s *Server) handleManualUnban(w http.ResponseWriter, r *http.Request) {
	var addresses []string
	if err := json.NewDecoder(r.Body).Decode(&addresses); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	removed := 0
	for _, addr := range addresses {
		if ok, err := s.engine.ManualUnban(r.Context(), addr); err == nil && ok {
			removed++
		}
	}
	writeJSON(w, http.StatusOK, okResp(map[string]int{"count": removed}))
}

func (s *Server) handleBanLogs(w http.ResponseWriter, r *http.Request) {
	page, _ := strconv.Atoi(r.URL.Query().Get("page"))
	pageSize, _ := strconv.Atoi(r.URL.Query().Get("pageSize"))
	if page <= 0 {
		page = 1
	}
	if pageSize <= 0 {
		pageSize = 20
	}
	entries, total, err := s.store.QueryBanLogs(r.Context(), page, pageSize)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	// Enrich downloader metadata from Manager when available
	for i := range entries {
		if dl, ok := s.dlManager.Get(entries[i].Downloader.ID); ok {
			entries[i].Downloader.Name = dl.Name()
			entries[i].Downloader.Type = dl.Type()
		}
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"page":    page,
		"size":    pageSize,
		"total":   total,
		"results": entries,
	}))
}

func (s *Server) handleBanRanks(w http.ResponseWriter, r *http.Request) {
	page, _ := strconv.Atoi(r.URL.Query().Get("page"))
	pageSize, _ := strconv.Atoi(r.URL.Query().Get("pageSize"))
	if page <= 0 {
		page = 1
	}
	if pageSize <= 0 {
		pageSize = 50
	}
	ranks, total, err := s.store.QueryBanRanks(r.Context(), page, pageSize)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"page":    page,
		"size":    pageSize,
		"total":   total,
		"results": ranks,
	}))
}

func (s *Server) handleListAlerts(w http.ResponseWriter, r *http.Request) {
	unread := r.URL.Query().Get("unread") != "false"
	alerts, err := s.store.ListAlerts(r.Context(), unread)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(alerts))
}

func (s *Server) handleDismissAlert(w http.ResponseWriter, r *http.Request) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("Invalid alert ID"))
		return
	}
	if err := s.store.DismissAlert(r.Context(), id); err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(nil))
}

func (s *Server) handleDismissAllAlerts(w http.ResponseWriter, r *http.Request) {
	if err := s.store.DismissAllAlerts(r.Context()); err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(nil))
}

func (s *Server) handleCounter(w http.ResponseWriter, r *http.Request) {
	m := s.engine.Metrics()
	totalHist, _ := s.store.TotalBanHistoryCount(r.Context())
	trackedSwarm, _ := s.store.CountTrackedSwarm(r.Context())
	weeklySessions, _ := s.store.CountWeeklySessions(r.Context())
	var blockRate float64
	if m.PeersChecked > 0 {
		blockRate = float64(m.SessionBans) / float64(m.PeersChecked)
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"checkCounter":      m.BanWaves,
		"peerBanCounter":    m.SessionBans,
		"peerUnbanCounter":  m.SessionUnbans,
		"banlistCounter":    m.ActiveBans,
		"bannedIpCounter":   m.ActiveBans,
		"peersBlockRate":    blockRate,
		"trackedSwarmCount": trackedSwarm,
		"wastedTraffic":     m.WastedTraffic,
		"weeklySessions":    weeklySessions,
		"banCounter":        totalHist,
	}))
}

func (s *Server) handleBanTrends(w http.ResponseWriter, r *http.Request) {
	start, end := parseTimeRange(r, 14*24*time.Hour)
	pts, err := s.store.QueryBanTrends(r.Context(), start, end)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(pts))
}

func (s *Server) handleTrafficChart(w http.ResponseWriter, r *http.Request) {
	end := time.Now()
	start := end.Add(-24 * time.Hour)
	buckets, err := s.store.QueryTraffic(r.Context(), start, end)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(buckets))
}

func (s *Server) handleBTNStatus(w http.ResponseWriter, _ *http.Request) {
	if s.opt.BTN == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{
			"enabled":   false,
			"abilities": []any{},
		}))
		return
	}
	writeJSON(w, http.StatusOK, okResp(struct {
		btn.Status
		Abilities []btn.AbilityStatus `json:"abilities"`
	}{
		Status:    s.opt.BTN.Status(),
		Abilities: s.opt.BTN.Abilities(),
	}))
}

func (s *Server) handlePlusStatus(w http.ResponseWriter, _ *http.Request) {
	if s.opt.Plus == nil {
		writeJSON(w, http.StatusOK, okResp(plus.Status{Activated: false}))
		return
	}
	writeJSON(w, http.StatusOK, okResp(s.opt.Plus.Status()))
}

func (s *Server) handleAutoSTUNStatus(w http.ResponseWriter, _ *http.Request) {
	if s.opt.NAT == nil {
		writeJSON(w, http.StatusOK, okResp(nat.Status{Enabled: false, NATType: "UNKNOWN"}))
		return
	}
	writeJSON(w, http.StatusOK, okResp(s.opt.NAT.Status()))
}

func (s *Server) handlePushTest(w http.ResponseWriter, r *http.Request) {
	var ch push.ChannelConfig
	if err := json.NewDecoder(r.Body).Decode(&ch); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	d := s.opt.Push
	if d == nil {
		d = push.NewDispatcher(nil)
	}
	if err := d.SendOne(r.Context(), ch, "PeerBanHelper-Go Test", "Push notification test succeeded."); err != nil {
		writeJSON(w, http.StatusOK, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okMsgResp("Test notification sent", nil))
}

func (s *Server) handleLogsHistory(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp(s.logs.History()))
}

func (s *Server) handleLogsLive(w http.ResponseWriter, r *http.Request) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")

	ch, unsub := s.logs.Subscribe()
	defer unsub()

	for _, entry := range s.logs.History() {
		b, _ := json.Marshal(entry)
		_, _ = fmt.Fprintf(w, "event: log\ndata: %s\n\n", b)
	}
	flusher.Flush()

	for {
		select {
		case <-r.Context().Done():
			return
		case entry, ok := <-ch:
			if !ok {
				return
			}
			b, _ := json.Marshal(entry)
			_, _ = fmt.Fprintf(w, "event: log\ndata: %s\n\n", b)
			flusher.Flush()
		}
	}
}

func (s *Server) handleBlocklistPlain(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, prefixes := s.engine.BanList().Snapshot()
	for _, p := range prefixes {
		start, end := prefixBounds(p)
		_, _ = fmt.Fprintf(w, "PeerBanHelper:%s-%s\n", start, end)
		if p.IsSingleIP() && p.Addr().Unmap().Is4() {
			b := p.Addr().Unmap().As4()
			mapped := fmt.Sprintf("::ffff:%x:%x", uint16(b[0])<<8|uint16(b[1]), uint16(b[2])<<8|uint16(b[3]))
			_, _ = fmt.Fprintf(w, "PeerBanHelper:%s-%s\n", mapped, mapped)
		}
	}
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func parseTimeRange(r *http.Request, defaultWindow time.Duration) (time.Time, time.Time) {
	end := time.Now()
	start := end.Add(-defaultWindow)
	if v := r.URL.Query().Get("endAt"); v != "" {
		if ms, err := strconv.ParseInt(v, 10, 64); err == nil && ms > 0 {
			end = time.UnixMilli(ms)
		}
	}
	if v := r.URL.Query().Get("startAt"); v != "" {
		if ms, err := strconv.ParseInt(v, 10, 64); err == nil && ms > 0 {
			start = time.UnixMilli(ms)
		}
	}
	return start, end
}

var tokenLineRe = regexp.MustCompile(`(?m)^([ 	]*token:[ 	]*).*$`)

func (s *Server) persistTokenToConfig(token string) {
	if s.cfgDir == "" || token == "" {
		return
	}
	candidates := []string{
		filepath.Join(s.cfgDir, "config", "config.yml"),
		filepath.Join(s.cfgDir, "config.yml"),
	}
	for _, p := range candidates {
		raw, err := os.ReadFile(p)
		if err != nil {
			continue
		}
		if tokenLineRe.Match(raw) {
			updated := tokenLineRe.ReplaceAll(raw, []byte(`${1}`+strconv.Quote(token)))
			_ = os.WriteFile(p, updated, 0o644)
		}
		return
	}
}

func constantTimeTokenEq(a, b string) bool {
	if len(a) != len(b) || len(b) == 0 {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

func formatPrefix(p netip.Prefix) string {
	if p.IsSingleIP() {
		return p.Addr().String()
	}
	return p.Masked().String()
}

func prefixBounds(p netip.Prefix) (string, string) {
	p = p.Masked()
	start := p.Addr().Unmap()
	if p.IsSingleIP() {
		return start.String(), start.String()
	}
	if start.Is4() {
		b := start.As4()
		hostBits := 32 - p.Bits()
		var mask uint32
		if hostBits >= 32 {
			mask = ^uint32(0)
		} else {
			mask = (uint32(1) << hostBits) - 1
		}
		v := (uint32(b[0])<<24 | uint32(b[1])<<16 | uint32(b[2])<<8 | uint32(b[3])) | mask
		end := netip.AddrFrom4([4]byte{byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)})
		return start.String(), end.String()
	}
	b := start.As16()
	for i := p.Bits(); i < 128; i++ {
		b[i/8] |= 1 << (7 - uint(i%8))
	}
	return start.String(), netip.AddrFrom16(b).String()
}

func (s *Server) persistMainConfig() {
	if s.cfgDir == "" || s.cfg == nil {
		return
	}
	p, ok := s.resolveEditableConfigPath("config.yml")
	if !ok {
		return
	}
	s.mu.RLock()
	cfgCopy := *s.cfg
	s.mu.RUnlock()
	_ = config.SaveMainConfig(p, &cfgCopy)
}

func (s *Server) persistProfileConfig() {
	if s.cfgDir == "" || s.opt.Profile == nil {
		return
	}
	p, ok := s.resolveEditableConfigPath("profile.yml")
	if !ok {
		return
	}
	s.mu.RLock()
	profCopy := *s.opt.Profile
	s.mu.RUnlock()
	_ = config.SaveProfileConfig(p, &profCopy)
}
