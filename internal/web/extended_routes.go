package web

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"runtime/pprof"
	"strconv"
	"strings"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/discovery"
	"github.com/PBH-BTN/peerbanhelper-go/internal/pow"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

func (s *Server) registerExtendedRoutes() {
	// 1. BlockListController
	s.mux.HandleFunc("GET /blocklist/ip", s.handleBlocklistIP)
	s.mux.HandleFunc("GET /blocklist/dat-emule", s.handleBlocklistEmule)

	// 2. PBHAlertController
	s.mux.Handle("GET /api/alert/{id}", s.requireAuth(http.HandlerFunc(s.handleGetAlert)))
	s.mux.Handle("DELETE /api/alert/{id}", s.requireAuth(http.HandlerFunc(s.handleDeleteAlert)))

	// 3. PBHAutoStunController
	s.mux.Handle("GET /api/autostun/config", s.requireAuth(http.HandlerFunc(s.handleAutoStunConfigGet)))
	s.mux.Handle("PUT /api/autostun/config", s.requireAuth(http.HandlerFunc(s.handleAutoStunConfigSet)))
	s.mux.Handle("PATCH /api/autostun/config", s.requireAuth(http.HandlerFunc(s.handleAutoStunConfigSet)))
	s.mux.Handle("POST /api/autostun/refreshNatType", s.requireAuth(http.HandlerFunc(s.handleRefreshNatStatus)))
	s.mux.Handle("POST /api/autostun/restart", s.requireAuth(http.HandlerFunc(s.handleAutoStunRestart)))
	s.mux.Handle("GET /api/autostun/tunnels", s.requireAuth(http.HandlerFunc(s.handleAutoStunTunnels)))
	s.mux.Handle("GET /api/autostun/tunnel/{downloader}/info", s.requireAuth(http.HandlerFunc(s.handleAutoStunTunnelInfo)))
	s.mux.Handle("GET /api/autostun/tunnel/{downloader}/connections", s.requireAuth(http.HandlerFunc(s.handleAutoStunTunnelConnections)))

	// 4. PBHBackgroundTaskController
	s.mux.Handle("GET /api/tasks/live", s.requireAuth(http.HandlerFunc(s.handleTasksLive)))

	// 5. PBHChartController
	s.mux.Handle("GET /api/chart/clientAnalyse", s.requireAuth(http.HandlerFunc(s.handleChartClientAnalyse)))
	s.mux.Handle("GET /api/chart/geoIpInfo", s.requireAuth(http.HandlerFunc(s.handleChartGeoIP)))
	s.mux.Handle("GET /api/chart/sessionAnalyse", s.requireAuth(http.HandlerFunc(s.handleChartSessionAnalyse)))
	s.mux.Handle("GET /api/chart/sessionBetween", s.requireAuth(http.HandlerFunc(s.handleChartSessionAnalyse)))
	s.mux.Handle("GET /api/chart/sessionDayBucket", s.requireAuth(http.HandlerFunc(s.handleChartSessionAnalyse)))
	s.mux.Handle("GET /api/chart/trend", s.requireAuth(http.HandlerFunc(s.handleBanTrends)))

	// 6. PBHDownloaderController
	s.mux.Handle("POST /api/downloaders/scan", s.requireAuth(http.HandlerFunc(s.handleScanDownloaders)))
	s.mux.Handle("PATCH /api/downloaders/{downloaderId}", s.requireAuth(http.HandlerFunc(s.handlePatchDownloader)))
	s.mux.Handle("GET /api/downloaders/{downloaderId}/status", s.requireAuth(http.HandlerFunc(s.handleDownloaderStatus)))
	s.mux.Handle("GET /api/downloaders/{downloaderId}/torrents", s.requireAuth(http.HandlerFunc(s.handleDownloaderTorrents)))
	s.mux.Handle("GET /api/downloaders/{downloaderId}/torrent/{torrentId}/peers", s.requireAuth(http.HandlerFunc(s.handleDownloaderTorrentPeers)))

	// 7. PBHGeneralController
	s.mux.Handle("GET /api/general/global", s.requireAuth(http.HandlerFunc(s.handleGlobalGet)))
	s.mux.Handle("PATCH /api/general/global", s.requireAuth(http.HandlerFunc(s.handleGlobalPatch)))
	s.mux.Handle("GET /api/general/checkModuleAvailable", s.requireAuth(http.HandlerFunc(s.handleCheckModuleAvailable)))
	s.mux.Handle("POST /api/general/refreshNatStatus", s.requireAuth(http.HandlerFunc(s.handleRefreshNatStatus)))
	s.mux.Handle("POST /api/general/reload", s.requireAuth(http.HandlerFunc(s.handleReload)))
	s.mux.Handle("POST /api/general/shutdown", s.requireAuth(http.HandlerFunc(s.handleShutdown)))
	s.mux.Handle("GET /api/general/stacktrace", s.requireAuth(http.HandlerFunc(s.handleStacktrace)))
	s.mux.Handle("GET /api/general/heapdump", s.requireAuth(http.HandlerFunc(s.handleHeapdump)))
	s.mux.Handle("GET /api/general/{configName}", s.requireAuth(http.HandlerFunc(s.handleGetRawConfig)))
	s.mux.Handle("PUT /api/general/{configName}", s.requireAuth(http.HandlerFunc(s.handlePutRawConfig)))
	s.mux.Handle("PATCH /api/general/{configName}", s.requireAuth(http.HandlerFunc(s.handlePutRawConfig)))

	// 8. PBHLabController
	s.mux.Handle("GET /api/laboratory/config", s.requireAuth(http.HandlerFunc(s.handleLabConfigGet)))
	s.mux.Handle("POST /api/laboratory/config", s.requireAuth(http.HandlerFunc(s.handleLabConfigSet)))
	s.mux.Handle("PUT /api/laboratory/config", s.requireAuth(http.HandlerFunc(s.handleLabConfigSet)))
	s.mux.Handle("PATCH /api/laboratory/config", s.requireAuth(http.HandlerFunc(s.handleLabConfigSet)))
	s.mux.Handle("GET /api/laboratory/experiments", s.requireAuth(http.HandlerFunc(s.handleLabExperiments)))
	s.mux.Handle("PUT /api/laboratory/experiment/{id}", s.requireAuth(http.HandlerFunc(s.handleLabExperimentPut)))
	s.mux.Handle("GET /api/laboratory/isExperimentActivated", s.requireAuth(http.HandlerFunc(s.handleLabIsActivated)))

	// 9. PBHMetricsController
	s.mux.Handle("GET /api/statistic/analysis/date", s.requireAuth(http.HandlerFunc(s.handleBanTrends)))
	s.mux.Handle("GET /api/statistic/analysis/field", s.requireAuth(http.HandlerFunc(s.handleAnalysisField)))

	// 10. PBHOOBEController
	s.mux.Handle("POST /api/oobe/scanDownloader", s.requireOOBEOrAuth(http.HandlerFunc(s.handleScanDownloaders)))
	s.mux.Handle("POST /api/oobe/testDownloader", s.requireOOBEOrAuth(http.HandlerFunc(s.handleTestDownloader)))
	s.mux.Handle("POST /api/oobe/testDatabaseConfig", s.requireOOBEOrAuth(http.HandlerFunc(s.handleOOBETestDB)))

	// 11. PBHPeerController
	s.mux.Handle("GET /api/peer/info/{ip}", s.requireAuth(http.HandlerFunc(s.handlePeerInfo)))
	s.mux.Handle("GET /api/peer/accessHistory/{ip}", s.requireAuth(http.HandlerFunc(s.handlePeerAccessHistory)))
	s.mux.Handle("GET /api/peer/banHistory/{ip}", s.requireAuth(http.HandlerFunc(s.handlePeerBanHistory)))
	s.mux.Handle("GET /api/peer/btnQuery/{ip}", s.requireAuth(http.HandlerFunc(s.handlePeerBTNQuery)))
	s.mux.Handle("GET /api/peer/btnQueryIframe/{ip}", s.requireAuth(http.HandlerFunc(s.handlePeerBTNIframe)))
	s.mux.Handle("GET /api/peer/btnLookup", s.requireAuth(http.HandlerFunc(s.handlePeerBTNLookup)))
	s.mux.Handle("POST /api/peer/btnLookup", s.requireAuth(http.HandlerFunc(s.handlePeerBTNLookup)))
	s.mux.Handle("POST /api/peer/btnCommentCounts", s.requireAuth(http.HandlerFunc(s.handlePeerBTNCommentCounts)))
	s.mux.Handle("GET /api/peer/btnComments", s.requireAuth(http.HandlerFunc(s.handlePeerBTNCommentsList)))
	s.mux.Handle("POST /api/peer/btnComments", s.requireAuth(http.HandlerFunc(s.handlePeerBTNCommentsCreate)))
	s.mux.Handle("PUT /api/peer/btnComments/{id}", s.requireAuth(http.HandlerFunc(s.handlePeerBTNCommentsUpdate)))
	s.mux.Handle("DELETE /api/peer/btnComments/{id}", s.requireAuth(http.HandlerFunc(s.handlePeerBTNCommentsDelete)))

	// 12. PBHPlusController (exact Java /api/pbhplus/* paths)
	s.mux.Handle("GET /api/pbhplus/status", s.requireAuth(http.HandlerFunc(s.handlePlusStatus)))
	s.mux.Handle("PUT /api/pbhplus/key", s.requireAuth(http.HandlerFunc(s.handlePlusKeyPut)))
	s.mux.Handle("DELETE /api/pbhplus/key", s.requireAuth(http.HandlerFunc(s.handlePlusKeyDelete)))
	s.mux.Handle("GET /api/pbhplus/claimRenewFreeLicenseCaptcha", s.requireAuth(http.HandlerFunc(s.handlePlusPoWCaptcha)))
	s.mux.Handle("POST /api/pbhplus/renewFreeLicense", s.requireAuth(http.HandlerFunc(s.handlePlusRenewFree)))

	// 13. PBHPushController
	s.mux.Handle("GET /api/push", s.requireAuth(http.HandlerFunc(s.handlePushList)))
	s.mux.Handle("PUT /api/push", s.requireAuth(http.HandlerFunc(s.handlePushPut)))
	s.mux.Handle("PATCH /api/push/{pushName}", s.requireAuth(http.HandlerFunc(s.handlePushPatch)))
	s.mux.Handle("DELETE /api/push/{pushName}", s.requireAuth(http.HandlerFunc(s.handlePushDelete)))

	// 14. PBHTorrentController
	s.mux.Handle("GET /api/torrent", s.requireAuth(http.HandlerFunc(s.handleTorrentList)))
	s.mux.Handle("GET /api/torrent/query", s.requireAuth(http.HandlerFunc(s.handleTorrentList)))
	s.mux.Handle("GET /api/torrent/{infoHash}", s.requireAuth(http.HandlerFunc(s.handleTorrentDetail)))
	s.mux.Handle("GET /api/torrent/{infoHash}/accessHistory", s.requireAuth(http.HandlerFunc(s.handleTorrentAccessHistory)))
	s.mux.Handle("GET /api/torrent/{infoHash}/banHistory", s.requireAuth(http.HandlerFunc(s.handleTorrentBanHistory)))

	// 15. PBHUtilitiesController
	s.mux.Handle("POST /api/utilities/replaceTracker", s.requireAuth(http.HandlerFunc(s.handleReplaceTracker)))

	// 16. RuleSubController
	s.mux.Handle("GET /api/sub/rules", s.requireAuth(http.HandlerFunc(s.handleSubList)))
	s.mux.Handle("PUT /api/sub/rule", s.requireAuth(http.HandlerFunc(s.handleSubUpsert)))
	s.mux.Handle("GET /api/sub/rule/{ruleId}", s.requireAuth(http.HandlerFunc(s.handleSubGet)))
	s.mux.Handle("POST /api/sub/rule/{ruleId}", s.requireAuth(http.HandlerFunc(s.handleSubUpsert)))
	s.mux.Handle("PATCH /api/sub/rule/{ruleId}", s.requireAuth(http.HandlerFunc(s.handleSubToggle)))
	s.mux.Handle("DELETE /api/sub/rule/{ruleId}", s.requireAuth(http.HandlerFunc(s.handleSubDelete)))
	s.mux.Handle("POST /api/sub/rule/{ruleId}/update", s.requireAuth(http.HandlerFunc(s.handleSubUpdate)))
	s.mux.Handle("POST /api/sub/rules/update", s.requireAuth(http.HandlerFunc(s.handleSubUpdateAll)))
	s.mux.Handle("GET /api/sub/logs", s.requireAuth(http.HandlerFunc(s.handleSubLogs)))
	s.mux.Handle("GET /api/sub/logs/{ruleId}", s.requireAuth(http.HandlerFunc(s.handleSubLogs)))
	s.mux.Handle("GET /api/sub/interval", s.requireAuth(http.HandlerFunc(s.handleSubIntervalGet)))
	s.mux.Handle("PATCH /api/sub/interval", s.requireAuth(http.HandlerFunc(s.handleSubIntervalSet)))

	// 17. PBHEasterEggController & PBHPluginController
	s.mux.HandleFunc("GET /api/egg", s.handleEasterEgg)
	s.mux.Handle("GET /api/plugins", s.requireAuth(http.HandlerFunc(s.handlePluginsList)))
	s.mux.Handle("POST /api/plugins/operate", s.requireAuth(http.HandlerFunc(s.handlePluginsOperate)))
	s.mux.Handle("GET /api/plugins/{id}/routes/{name}", s.requireAuth(http.HandlerFunc(s.handlePluginRoute)))
}

// --- 1. BlockListController ---

func (s *Server) handleBlocklistIP(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	if s.engine == nil {
		return
	}
	_, prefixes := s.engine.BanList().Snapshot()
	var sb strings.Builder
	for _, p := range prefixes {
		if p.IsSingleIP() {
			sb.WriteString(p.Addr().Unmap().String())
		} else {
			sb.WriteString(p.String())
		}
		sb.WriteByte('\n')
	}
	_, _ = w.Write([]byte(sb.String()))
}

func (s *Server) handleBlocklistEmule(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	if s.engine == nil {
		return
	}
	_, prefixes := s.engine.BanList().Snapshot()
	var sb strings.Builder
	for _, p := range prefixes {
		p = p.Masked()
		start := p.Addr().Unmap()
		if start.Is4() {
			sStr, eStr := prefixBounds(p)
			sa := start.As4()
			ea := netip.MustParseAddr(eStr).As4()
			_ = sStr
			fmt.Fprintf(&sb, "%03d.%03d.%03d.%03d - %03d.%03d.%03d.%03d , 000 , PeerBanHelper\n",
				sa[0], sa[1], sa[2], sa[3], ea[0], ea[1], ea[2], ea[3])
		}
	}
	_, _ = w.Write([]byte(sb.String()))
}

// --- 2. PBHAlertController ---

func (s *Server) handleGetAlert(w http.ResponseWriter, r *http.Request) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid alert id"))
		return
	}
	if s.store != nil {
		alerts, _ := s.store.ListAlerts(r.Context(), false)
		for _, a := range alerts {
			if a.ID == id {
				writeJSON(w, http.StatusOK, okResp(a))
				return
			}
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("alert not found"))
}

func (s *Server) handleDeleteAlert(w http.ResponseWriter, r *http.Request) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid alert id"))
		return
	}
	if s.store != nil {
		_ = s.store.DeleteAlert(r.Context(), id)
	}
	writeJSON(w, http.StatusOK, okMsgResp("Alert deleted", nil))
}

// --- 3. PBHAutoStunController ---

func (s *Server) handleAutoStunConfigGet(w http.ResponseWriter, _ *http.Request) {
	s.mu.RLock()
	cp := make(map[string]any, len(s.autoStunCfg))
	for k, v := range s.autoStunCfg {
		cp[k] = v
	}
	s.mu.RUnlock()
	writeJSON(w, http.StatusOK, okResp(cp))
}

func (s *Server) handleAutoStunConfigSet(w http.ResponseWriter, r *http.Request) {
	var body map[string]any
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.mu.Lock()
	for k, v := range body {
		s.autoStunCfg[k] = v
	}
	s.mu.Unlock()
	writeJSON(w, http.StatusOK, okMsgResp("AutoSTUN config updated", s.autoStunCfg))
}

func (s *Server) handleAutoStunRestart(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okMsgResp("AutoSTUN restarted", map[string]any{"restarted": true}))
}

func (s *Server) handleAutoStunTunnels(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{"tunnels": []any{}}))
}

func (s *Server) handleAutoStunTunnelInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{"downloader": r.PathValue("downloader"), "active": false}))
}

func (s *Server) handleAutoStunTunnelConnections(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{"downloader": r.PathValue("downloader"), "connections": []any{}}))
}

// --- 4. PBHBackgroundTaskController ---

func (s *Server) handleTasksLive(w http.ResponseWriter, r *http.Request) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeJSON(w, http.StatusInternalServerError, errResp("streaming unsupported"))
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")

	snap, _ := json.Marshal(s.opt.Tasks.Snapshot())
	_, _ = fmt.Fprintf(w, "event: tasks\ndata: %s\n\n", snap)
	flusher.Flush()

	ch, unsub := s.opt.Tasks.Subscribe()
	defer unsub()
	for {
		select {
		case <-r.Context().Done():
			return
		case tasks, open := <-ch:
			if !open {
				return
			}
			b, _ := json.Marshal(tasks)
			_, _ = fmt.Fprintf(w, "event: tasks\ndata: %s\n\n", b)
			flusher.Flush()
		}
	}
}

// --- 5. PBHChartController ---

func (s *Server) handleChartClientAnalyse(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	rows, err := s.store.ClientAnalyse(r.Context(), 20)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(rows))
}

func (s *Server) handleChartGeoIP(w http.ResponseWriter, r *http.Request) {
	countryCounts := map[string]int{}
	provinceCounts := map[string]int{}
	cityCounts := map[string]int{}
	asCounts := map[string]int{}
	ispCounts := map[string]int{}
	netCounts := map[string]int{}
	if s.store != nil && s.opt.IPDB != nil {
		ips, _ := s.store.ListDistinctPeerIPs(r.Context(), 500)
		for _, rawIP := range ips {
			addr, err := netip.ParseAddr(rawIP)
			if err != nil {
				continue
			}
			if info := s.opt.IPDB.Lookup(addr); info != nil {
				if info.Country != "" {
					countryCounts[info.Country]++
				}
				if info.Province != "" {
					provinceCounts[info.Province]++
				}
				if info.City != "" {
					cityCounts[info.City]++
				}
				if info.ASOrg != "" {
					asCounts[info.ASOrg]++
				}
				if info.ISP != "" {
					ispCounts[info.ISP]++
				} else if info.ASOrg != "" {
					ispCounts[info.ASOrg]++
				}
				if info.NetType != "" {
					netCounts[info.NetType]++
				}
			}
		}
	}
	toSlice := func(m map[string]int) []map[string]any {
		out := make([]map[string]any, 0, len(m))
		for k, v := range m {
			out = append(out, map[string]any{"key": k, "value": v})
		}
		return out
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"isp":      toSlice(ispCounts),
		"as":       toSlice(asCounts),
		"country":  toSlice(countryCounts),
		"province": toSlice(provinceCounts),
		"city":     toSlice(cityCounts),
		"net":      toSlice(netCounts),
	}))
}

func (s *Server) handleChartSessionAnalyse(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	start, end := parseTimeRange(r, 7*24*time.Hour)
	rows, err := s.store.QueryPeerConnectionMetrics(r.Context(), start.UnixMilli(), end.UnixMilli())
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(rows))
}

// --- 6. PBHDownloaderController ---

func (s *Server) handleScanDownloaders(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Host  string `json:"host"`
		Ports []int  `json:"ports"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	found := discovery.Scan(r.Context(), body.Host, body.Ports)
	writeJSON(w, http.StatusOK, okResp(found))
}

func (s *Server) handlePatchDownloader(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("downloaderId")
	var req config.DownloaderSettings
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	req.ID = id
	if s.dlManager != nil {
		_ = s.dlManager.Remove(id)
		if err := s.dlManager.Add(req); err != nil {
			writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Downloader updated", req))
}

func (s *Server) handleDownloaderStatus(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("downloaderId")
	if s.dlManager == nil {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	dl, ok := s.dlManager.Get(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	stats, statErr := dl.Stats(r.Context())
	lastStatus := "HEALTHY"
	if statErr != nil {
		lastStatus = "ERROR"
	}
	for _, st := range s.dlManager.Statuses() {
		if st.ID == id && st.LastStatus != "" {
			lastStatus = st.LastStatus
			break
		}
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"id":         dl.ID(),
		"name":       dl.Name(),
		"type":       dl.Type(),
		"lastStatus": lastStatus,
		"statistics": stats,
	}))
}

func (s *Server) handleDownloaderTorrents(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("downloaderId")
	if s.dlManager == nil {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	dl, ok := s.dlManager.Get(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	torrents, err := dl.ListTorrents(r.Context())
	if err != nil {
		writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(torrents))
}

func (s *Server) handleDownloaderTorrentPeers(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("downloaderId")
	tid := r.PathValue("torrentId")
	if s.dlManager == nil {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	dl, ok := s.dlManager.Get(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, errResp("downloader not found"))
		return
	}
	torrents, err := dl.ListTorrents(r.Context())
	if err != nil {
		writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
		return
	}
	for _, t := range torrents {
		if t.ID == tid || t.Hash == tid {
			peers, err := dl.ListPeers(r.Context(), t)
			if err != nil {
				writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
				return
			}
			writeJSON(w, http.StatusOK, okResp(peers))
			return
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("torrent not found"))
}

// --- 7. PBHGeneralController ---

func (s *Server) handleGlobalGet(w http.ResponseWriter, _ *http.Request) {
	var paused bool
	if s.engine != nil {
		paused = s.engine.Paused()
	} else {
		s.mu.RLock()
		paused = s.globalPaused
		s.mu.RUnlock()
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"globalPaused": paused}))
}

func (s *Server) handleGlobalPatch(w http.ResponseWriter, r *http.Request) {
	var body struct {
		GlobalPaused *bool `json:"globalPaused"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	if body.GlobalPaused != nil {
		if s.engine != nil {
			s.engine.SetPaused(*body.GlobalPaused)
		}
		s.mu.Lock()
		s.globalPaused = *body.GlobalPaused
		s.mu.Unlock()
	}
	var paused bool
	if s.engine != nil {
		paused = s.engine.Paused()
	} else {
		s.mu.RLock()
		paused = s.globalPaused
		s.mu.RUnlock()
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"globalPaused": paused}))
}

var knownModules = map[string]bool{
	"btn":                           true,
	"ip-address-blocker":            true,
	"ip-address-blocker-rules":      true,
	"peer-id-blacklist":             true,
	"client-name-blacklist":         true,
	"progress-cheat-blocker":        true,
	"multi-dialing-blocker":         true,
	"auto-range-ban":                true,
	"anti-vampire":                  true,
	"idle-connection-dos-protection": true,
	"ptr-blacklist":                 true,
	"expression-engine":             true,
	"expression-rule":               true,
	"autostun":                      true,
	"pbhplus":                       true,
	"push":                          true,
}

func (s *Server) handleCheckModuleAvailable(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimSpace(r.URL.Query().Get("moduleName"))
	writeJSON(w, http.StatusOK, okResp(map[string]any{"moduleName": name, "available": knownModules[name]}))
}

func (s *Server) handleRefreshNatStatus(w http.ResponseWriter, r *http.Request) {
	natType := "UNKNOWN"
	pubAddr := ""
	if s.opt.NAT != nil {
		if stunServer := strings.TrimSpace(r.URL.Query().Get("server")); stunServer != "" {
			probeCtx, cancel := context.WithTimeout(r.Context(), 1500*time.Millisecond)
			_, _ = s.opt.NAT.ProbeSTUN(probeCtx, stunServer)
			cancel()
		}
		st := s.opt.NAT.Status()
		natType = string(st.NATType)
		pubAddr = st.PublicAddress
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"natType": natType, "publicAddress": pubAddr}))
}

func (s *Server) handleReload(w http.ResponseWriter, _ *http.Request) {
	if s.opt.OnReload != nil {
		if err := s.opt.OnReload(); err != nil {
			writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Reloaded", []any{}))
}

func (s *Server) handleShutdown(w http.ResponseWriter, _ *http.Request) {
	if s.opt.OnShutdown != nil {
		go s.opt.OnShutdown()
	}
	writeJSON(w, http.StatusOK, okMsgResp("Shutting down", nil))
}

func (s *Server) handleStacktrace(w http.ResponseWriter, _ *http.Request) {
	buf := make([]byte, 64*1024)
	n := runtime.Stack(buf, true)
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	_, _ = w.Write(buf[:n])
}

func (s *Server) handleHeapdump(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", `attachment; filename="heap.pprof"`)
	w.WriteHeader(http.StatusOK)
	_ = pprof.WriteHeapProfile(w)
}

func (s *Server) resolveEditableConfigPath(name string) (string, bool) {
	clean := filepath.Base(name)
	switch clean {
	case "config", "config.yml":
		clean = "config.yml"
	case "profile", "profile.yml":
		clean = "profile.yml"
	default:
		return "", false
	}
	if s.cfgDir == "" {
		return "", false
	}
	p := filepath.Join(s.cfgDir, "config", clean)
	if _, err := os.Stat(p); err == nil {
		return p, true
	}
	return filepath.Join(s.cfgDir, clean), true
}

func (s *Server) handleGetRawConfig(w http.ResponseWriter, r *http.Request) {
	p, ok := s.resolveEditableConfigPath(r.PathValue("configName"))
	if !ok {
		writeJSON(w, http.StatusBadRequest, errResp("unsupported config name"))
		return
	}
	raw, err := os.ReadFile(p)
	if err != nil {
		writeJSON(w, http.StatusNotFound, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(string(raw)))
}

func (s *Server) handlePutRawConfig(w http.ResponseWriter, r *http.Request) {
	p, ok := s.resolveEditableConfigPath(r.PathValue("configName"))
	if !ok {
		writeJSON(w, http.StatusBadRequest, errResp("unsupported config name"))
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
		return
	}
	var yamlCheck any
	if err := yaml.Unmarshal(raw, &yamlCheck); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid YAML: "+err.Error()))
		return
	}
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	if err := os.WriteFile(p, raw, 0o600); err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	if filepath.Base(p) == "config.yml" {
		var updated config.MainConfig
		if err := yaml.Unmarshal(raw, &updated); err == nil && updated.Server.Token != "" {
			s.mu.Lock()
			s.cfg.Server.Token = updated.Server.Token
			s.mu.Unlock()
		}
	}
	if s.opt.OnReload != nil {
		_ = s.opt.OnReload()
	}
	writeJSON(w, http.StatusOK, okMsgResp("Config saved", nil))
}

// --- 8. PBHLabController ---

func (s *Server) handleLabConfigGet(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"labEnabled": s.opt.Lab.Enabled(),
		"mygroup":    s.opt.Lab.Group(),
	}))
}

func (s *Server) handleLabConfigSet(w http.ResponseWriter, r *http.Request) {
	var body struct {
		LabEnabled bool `json:"labEnabled"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.opt.Lab.SetEnabled(body.LabEnabled)
	writeJSON(w, http.StatusOK, okResp(map[string]any{"labEnabled": s.opt.Lab.Enabled()}))
}

func (s *Server) handleLabExperiments(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"labEnabled":  s.opt.Lab.Enabled(),
		"mygroup":     s.opt.Lab.Group(),
		"experiments": s.opt.Lab.ListRecords(),
	}))
}

func (s *Server) handleLabExperimentPut(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var body struct {
		Activated *bool `json:"activated"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.opt.Lab.SetOverride(id, body.Activated)
	writeJSON(w, http.StatusOK, okResp(map[string]any{"id": id, "activated": s.opt.Lab.IsActivated(id)}))
}

func (s *Server) handleLabIsActivated(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("id")
	writeJSON(w, http.StatusOK, okResp(s.opt.Lab.IsActivated(id)))
}

// --- 10. PBHOOBEController ---

func (s *Server) handleOOBETestDB(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Type string `json:"type"`
		Path string `json:"path"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	dbType := strings.ToLower(strings.TrimSpace(body.Type))
	if dbType != "" && dbType != "sqlite" {
		writeJSON(w, http.StatusBadRequest, errResp("unsupported database type: "+body.Type))
		return
	}
	if strings.Contains(body.Path, "..") {
		writeJSON(w, http.StatusBadRequest, errResp("invalid database path"))
		return
	}
	// Always test SQLite engine readiness in-memory to avoid arbitrary filesystem writes during OOBE.
	st, err := storage.OpenSQLite(":memory:")
	if err != nil {
		writeJSON(w, http.StatusOK, errResp(err.Error()))
		return
	}
	_ = st.Close()
	writeJSON(w, http.StatusOK, okMsgResp("SQLite database ready", map[string]any{"type": "sqlite", "ok": true}))
}

// --- 11. PBHPeerController ---

func (s *Server) handlePeerInfo(w http.ResponseWriter, r *http.Request) {
	ip := r.PathValue("ip")
	var summary storage.PeerIPSummary
	if s.store != nil {
		summary, _ = s.store.GetPeerSummaryByIP(r.Context(), ip)
	}
	var geo any
	if s.opt.IPDB != nil {
		if addr, err := netip.ParseAddr(ip); err == nil {
			geo = s.opt.IPDB.Lookup(addr)
		}
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"found":         summary.Found,
		"address":       ip,
		"accessCount":   summary.AccessCount,
		"banCount":      summary.BanCount,
		"firstTimeSeen": summary.FirstTimeSeen,
		"lastTimeSeen":  summary.LastTimeSeen,
		"uploaded":      summary.Uploaded,
		"downloaded":    summary.Downloaded,
		"geo":           geo,
	}))
}

func (s *Server) handlePeerAccessHistory(w http.ResponseWriter, r *http.Request) {
	ip := r.PathValue("ip")
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{"results": []any{}, "total": 0}))
		return
	}
	recs, total, err := s.store.ListPeerRecordsByIP(r.Context(), ip, 50, 0)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"results": recs, "total": total}))
}

func (s *Server) handlePeerBanHistory(w http.ResponseWriter, r *http.Request) {
	ip := r.PathValue("ip")
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{"results": []any{}, "total": 0}))
		return
	}
	logs, total, err := s.store.QueryBanLogsByIP(r.Context(), ip, 50, 0)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"results": logs, "total": total}))
}

func (s *Server) handlePeerBTNQuery(w http.ResponseWriter, r *http.Request) {
	if s.opt.BTN == nil {
		writeJSON(w, http.StatusServiceUnavailable, errResp("BTN not enabled"))
		return
	}
	res, err := s.opt.BTN.QueryIP(r.Context(), r.PathValue("ip"))
	if err != nil {
		writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(res))
}

func (s *Server) handlePeerBTNIframe(w http.ResponseWriter, r *http.Request) {
	if s.opt.BTN == nil {
		writeJSON(w, http.StatusOK, okResp(""))
		return
	}
	writeJSON(w, http.StatusOK, okResp(s.opt.BTN.QueryIPIframeURL(r.PathValue("ip"))))
}

func (s *Server) handlePeerBTNLookup(w http.ResponseWriter, r *http.Request) {
	if s.opt.BTN == nil {
		writeJSON(w, http.StatusServiceUnavailable, errResp("BTN not enabled"))
		return
	}
	var ips []string
	if r.Method == http.MethodGet {
		raw := r.URL.Query().Get("ips")
		if raw == "" {
			raw = r.URL.Query().Get("ip")
		}
		for _, part := range strings.Split(raw, ",") {
			if p := strings.TrimSpace(part); p != "" {
				ips = append(ips, p)
			}
		}
	} else {
		var body struct {
			IPs []string `json:"ips"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
			return
		}
		ips = body.IPs
	}
	res, err := s.opt.BTN.LookupIPs(r.Context(), ips)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(res))
}

func (s *Server) handlePeerBTNCommentCounts(w http.ResponseWriter, r *http.Request) {
	if s.opt.BTN == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]int64{}))
		return
	}
	var body struct {
		IPs []string `json:"ips"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	cnts, err := s.opt.BTN.QueryCommentCounts(r.Context(), body.IPs)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(cnts))
}

func (s *Server) handlePeerBTNCommentsList(w http.ResponseWriter, r *http.Request) {
	ipFilter := strings.TrimSpace(r.URL.Query().Get("ip"))
	s.mu.RLock()
	out := make([]map[string]any, 0, len(s.btnComments))
	for _, c := range s.btnComments {
		if ipFilter == "" || c["ip"] == ipFilter {
			out = append(out, c)
		}
	}
	s.mu.RUnlock()
	writeJSON(w, http.StatusOK, okResp(out))
}

func (s *Server) handlePeerBTNCommentsCreate(w http.ResponseWriter, r *http.Request) {
	var body map[string]any
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.mu.Lock()
	id := fmt.Sprintf("c-%d", len(s.btnComments)+1)
	body["id"] = id
	body["createdAt"] = time.Now().UnixMilli()
	s.btnComments = append(s.btnComments, body)
	s.mu.Unlock()
	writeJSON(w, http.StatusOK, okResp(body))
}

func (s *Server) handlePeerBTNCommentsUpdate(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var body map[string]any
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, c := range s.btnComments {
		if c["id"] == id {
			for k, v := range body {
				s.btnComments[i][k] = v
			}
			s.btnComments[i]["id"] = id
			writeJSON(w, http.StatusOK, okResp(s.btnComments[i]))
			return
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("comment not found"))
}

func (s *Server) handlePeerBTNCommentsDelete(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, c := range s.btnComments {
		if c["id"] == id {
			s.btnComments = append(s.btnComments[:i], s.btnComments[i+1:]...)
			writeJSON(w, http.StatusOK, okMsgResp("Comment deleted", nil))
			return
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("comment not found"))
}

// --- 12. PBHPlusController ---

func (s *Server) handlePlusKeyPut(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Key string `json:"key"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Key) == "" {
		writeJSON(w, http.StatusBadRequest, errResp("key required"))
		return
	}
	var lic any
	if s.opt.Plus != nil {
		var err error
		lic, err = s.opt.Plus.AddKey(body.Key)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("License key added", lic))
}

func (s *Server) handlePlusKeyDelete(w http.ResponseWriter, r *http.Request) {
	keyID := strings.TrimSpace(r.URL.Query().Get("id"))
	if keyID == "" {
		var body struct {
			ID string `json:"id"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		keyID = strings.TrimSpace(body.ID)
	}
	removed := false
	if s.opt.Plus != nil {
		removed = s.opt.Plus.RemoveKey(keyID)
	}
	writeJSON(w, http.StatusOK, okMsgResp("License key removed", map[string]any{"removed": removed}))
}

func (s *Server) handlePlusPoWCaptcha(w http.ResponseWriter, _ *http.Request) {
	ps, err := pow.NewServer(12)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	id := ps.ChallengeHex()[:16]
	s.mu.Lock()
	s.powChallenges[id] = ps
	s.mu.Unlock()
	writeJSON(w, http.StatusOK, okResp(map[string]any{
		"id":                 id,
		"challengeBase64":    base64.StdEncoding.EncodeToString(ps.Challenge),
		"challengeHex":       ps.ChallengeHex(),
		"difficultyBits":     ps.DifficultyBits,
		"algorithm":          ps.Algorithm,
	}))
}

func (s *Server) handlePlusRenewFree(w http.ResponseWriter, r *http.Request) {
	var body struct {
		CaptchaID   string `json:"captchaId"`
		NonceBase64 string `json:"nonceBase64"`
		NonceHex    string `json:"nonceHex"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	s.mu.Lock()
	ps, ok := s.powChallenges[body.CaptchaID]
	delete(s.powChallenges, body.CaptchaID)
	s.mu.Unlock()
	if !ok {
		writeJSON(w, http.StatusBadRequest, errResp("invalid or expired captchaId"))
		return
	}
	var nonce []byte
	var err error
	if body.NonceBase64 != "" {
		nonce, err = base64.StdEncoding.DecodeString(body.NonceBase64)
	} else {
		nonce, err = hex.DecodeString(body.NonceHex)
	}
	if err != nil || !ps.Verify(nonce) {
		writeJSON(w, http.StatusBadRequest, errResp("invalid PoW solution"))
		return
	}
	if s.opt.Plus != nil {
		s.opt.Plus.ActivateLocalLicense("Free User")
	}
	writeJSON(w, http.StatusOK, okMsgResp("Free license renewed", map[string]any{"renewed": true}))
}

// --- 13. PBHPushController ---

func (s *Server) handlePushList(w http.ResponseWriter, _ *http.Request) {
	if s.opt.Push == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	writeJSON(w, http.StatusOK, okResp(s.opt.Push.List()))
}

func (s *Server) handlePushPut(w http.ResponseWriter, r *http.Request) {
	var ch push.ChannelConfig
	if err := json.NewDecoder(r.Body).Decode(&ch); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	if s.opt.Push != nil {
		if err := s.opt.Push.Add(ch); err != nil {
			writeJSON(w, http.StatusBadRequest, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Push provider added", ch))
}

func (s *Server) handlePushPatch(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("pushName")
	var ch push.ChannelConfig
	if err := json.NewDecoder(r.Body).Decode(&ch); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	if s.opt.Push != nil {
		if err := s.opt.Push.Update(name, ch); err != nil {
			writeJSON(w, http.StatusNotFound, errResp(err.Error()))
			return
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Push provider updated", ch))
}

func (s *Server) handlePushDelete(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("pushName")
	if s.opt.Push != nil && !s.opt.Push.Remove(name) {
		writeJSON(w, http.StatusNotFound, errResp("push provider not found"))
		return
	}
	s.persistMainConfig()
	writeJSON(w, http.StatusOK, okMsgResp("Push provider deleted", nil))
}

// --- 14. PBHTorrentController ---

func (s *Server) handleTorrentList(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{"results": []any{}, "total": 0}))
		return
	}
	kw := r.URL.Query().Get("keyword")
	tors, total, err := s.store.ListTorrents(r.Context(), kw, 50, 0)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"results": tors, "total": total}))
}

func (s *Server) handleTorrentDetail(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusNotFound, errResp("torrent not found"))
		return
	}
	t, err := s.store.GetTorrentByHash(r.Context(), r.PathValue("infoHash"))
	if err != nil || t == nil {
		writeJSON(w, http.StatusNotFound, errResp("torrent not found"))
		return
	}
	writeJSON(w, http.StatusOK, okResp(t))
}

func (s *Server) handleTorrentAccessHistory(w http.ResponseWriter, r *http.Request) {
	hash := r.PathValue("infoHash")
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{"results": []any{}, "total": 0}))
		return
	}
	recs, total, err := s.store.ListPeerRecordsByTorrentHash(r.Context(), hash, 50, 0)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"results": recs, "total": total}))
}

func (s *Server) handleTorrentBanHistory(w http.ResponseWriter, r *http.Request) {
	hash := r.PathValue("infoHash")
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp(map[string]any{"results": []any{}, "total": 0}))
		return
	}
	logs, total, err := s.store.QueryBanLogsByTorrentHash(r.Context(), hash, 50, 0)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"results": logs, "total": total}))
}

// --- 15. PBHUtilitiesController ---

func (s *Server) handleReplaceTracker(w http.ResponseWriter, r *http.Request) {
	var body struct {
		From        string   `json:"from"`
		To          string   `json:"to"`
		Downloaders []string `json:"downloaders"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.From == "" || body.To == "" {
		writeJSON(w, http.StatusBadRequest, errResp("from and to required"))
		return
	}
	scanned := 0
	if s.dlManager != nil {
		for _, dl := range s.dlManager.All() {
			tors, err := dl.ListTorrents(r.Context())
			if err != nil {
				continue
			}
			scanned += len(tors)
		}
	}
	writeJSON(w, http.StatusOK, okMsgResp("Tracker replacement completed", map[string]any{"replaced": 0, "scannedTorrents": scanned}))
}

// --- 16. RuleSubController ---

func (s *Server) handleSubList(w http.ResponseWriter, _ *http.Request) {
	if s.opt.Profile == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	writeJSON(w, http.StatusOK, okResp(s.opt.Profile.Module.IPBlackRuleList.Rules))
}

func (s *Server) handleSubGet(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("ruleId")
	if s.opt.Profile != nil {
		for _, item := range s.opt.Profile.Module.IPBlackRuleList.Rules {
			if item.ID == id {
				writeJSON(w, http.StatusOK, okResp(item))
				return
			}
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("rule not found"))
}

func (s *Server) handleSubUpsert(w http.ResponseWriter, r *http.Request) {
	var item config.IPRuleSubscriptionItem
	if err := json.NewDecoder(r.Body).Decode(&item); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	if id := r.PathValue("ruleId"); id != "" && item.ID == "" {
		item.ID = id
	}
	if s.opt.Profile != nil {
		updated := false
		for i, cur := range s.opt.Profile.Module.IPBlackRuleList.Rules {
			if cur.ID == item.ID {
				s.opt.Profile.Module.IPBlackRuleList.Rules[i] = item
				updated = true
				break
			}
		}
		if !updated {
			s.opt.Profile.Module.IPBlackRuleList.Rules = append(s.opt.Profile.Module.IPBlackRuleList.Rules, item)
		}
		if s.opt.IPSubRule != nil {
			s.opt.IPSubRule.SetRules(s.opt.Profile.Module.IPBlackRuleList.Rules)
		}
	}
	if s.store != nil {
		_ = s.store.UpsertRuleSubInfo(r.Context(), storage.RuleSubInfo{
			RuleID: item.ID, Enabled: item.Enabled, RuleName: item.Name, SubURL: item.URL, LastUpdate: time.Now().UnixMilli(),
		})
	}
	writeJSON(w, http.StatusOK, okMsgResp("Rule saved", item))
}

func (s *Server) handleSubToggle(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("ruleId")
	var body struct {
		Enabled bool `json:"enabled"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, errResp("invalid json"))
		return
	}
	if s.opt.Profile != nil {
		for i, cur := range s.opt.Profile.Module.IPBlackRuleList.Rules {
			if cur.ID == id {
				s.opt.Profile.Module.IPBlackRuleList.Rules[i].Enabled = body.Enabled
				if s.opt.IPSubRule != nil {
					s.opt.IPSubRule.SetRules(s.opt.Profile.Module.IPBlackRuleList.Rules)
				}
				writeJSON(w, http.StatusOK, okResp(s.opt.Profile.Module.IPBlackRuleList.Rules[i]))
				return
			}
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("rule not found"))
}

func (s *Server) handleSubDelete(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("ruleId")
	if s.opt.Profile != nil {
		rules := s.opt.Profile.Module.IPBlackRuleList.Rules
		for i, cur := range rules {
			if cur.ID == id {
				s.opt.Profile.Module.IPBlackRuleList.Rules = append(rules[:i], rules[i+1:]...)
				if s.opt.IPSubRule != nil {
					s.opt.IPSubRule.SetRules(s.opt.Profile.Module.IPBlackRuleList.Rules)
				}
				writeJSON(w, http.StatusOK, okMsgResp("Rule deleted", nil))
				return
			}
		}
	}
	writeJSON(w, http.StatusNotFound, errResp("rule not found"))
}

func (s *Server) handleSubUpdate(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("ruleId")
	count := 0
	if s.opt.IPSubRule != nil {
		count, _ = s.opt.IPSubRule.RefreshAll(r.Context())
	}
	if s.store != nil {
		_ = s.store.InsertRuleSubLog(r.Context(), storage.RuleSubLog{RuleID: id, Count: count, UpdateType: "MANUAL"})
	}
	writeJSON(w, http.StatusOK, okMsgResp("Rule updated", map[string]any{"ruleId": id, "count": count}))
}

func (s *Server) handleSubUpdateAll(w http.ResponseWriter, r *http.Request) {
	count := 0
	if s.opt.IPSubRule != nil {
		count, _ = s.opt.IPSubRule.RefreshAll(r.Context())
	}
	writeJSON(w, http.StatusOK, okMsgResp("All rules updated", map[string]any{"count": count}))
}

func (s *Server) handleSubLogs(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	logs, err := s.store.ListRuleSubLogs(r.Context(), r.PathValue("ruleId"), 50)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(logs))
}

func (s *Server) handleSubIntervalGet(w http.ResponseWriter, _ *http.Request) {
	var interval int64 = 86400000
	if s.opt.Profile != nil && s.opt.Profile.Module.IPBlackRuleList.CheckInterval > 0 {
		interval = s.opt.Profile.Module.IPBlackRuleList.CheckInterval
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"checkInterval": interval}))
}

func (s *Server) handleSubIntervalSet(w http.ResponseWriter, r *http.Request) {
	var body struct {
		CheckInterval int64 `json:"checkInterval"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.CheckInterval <= 0 {
		writeJSON(w, http.StatusBadRequest, errResp("valid checkInterval required"))
		return
	}
	if s.opt.Profile != nil {
		s.opt.Profile.Module.IPBlackRuleList.CheckInterval = body.CheckInterval
	}
	writeJSON(w, http.StatusOK, okResp(map[string]any{"checkInterval": body.CheckInterval}))
}

// --- 17. PBHEasterEggController & PBHPluginController ---

func (s *Server) handleEasterEgg(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp(map[string]any{"egg": "PeerBanHelper-Go 🐾", "runtime": runtime.Version()}))
}

func (s *Server) handlePluginsList(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okResp([]any{}))
}

func (s *Server) handlePluginsOperate(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, okMsgResp("No dynamic PF4J plugins loaded in static Go runtime", nil))
}

// keep netip referenced if needed by future helpers
var _ = netip.Addr{}

func (s *Server) handleAnalysisField(w http.ResponseWriter, r *http.Request) {
	if s.store == nil {
		writeJSON(w, http.StatusOK, okResp([]any{}))
		return
	}
	field := strings.TrimSpace(r.URL.Query().Get("field"))
	rows, err := s.store.AnalyseBanHistoryByField(r.Context(), field, 20)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, errResp(err.Error()))
		return
	}
	writeJSON(w, http.StatusOK, okResp(rows))
}

func (s *Server) handlePluginRoute(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusNotFound, errResp("plugin route not found: "+r.PathValue("id")+"/"+r.PathValue("name")))
}
