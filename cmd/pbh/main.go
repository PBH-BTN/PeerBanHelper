package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/banpipeline"
	"github.com/PBH-BTN/peerbanhelper-go/internal/btn"
	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/aria2next"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/biglybt"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/bitcomet"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/deluge"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/qbittorrent"
	"github.com/PBH-BTN/peerbanhelper-go/internal/downloader/transmission"
	"github.com/PBH-BTN/peerbanhelper-go/internal/ipdb"
	"github.com/PBH-BTN/peerbanhelper-go/internal/lab"
	"github.com/PBH-BTN/peerbanhelper-go/internal/module/rule"
	"github.com/PBH-BTN/peerbanhelper-go/internal/monitor"
	"github.com/PBH-BTN/peerbanhelper-go/internal/nat"
	"github.com/PBH-BTN/peerbanhelper-go/internal/task"
	"github.com/PBH-BTN/peerbanhelper-go/internal/plus"
	"github.com/PBH-BTN/peerbanhelper-go/internal/push"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
	"github.com/PBH-BTN/peerbanhelper-go/internal/web"
)

func main() {
	dataDir := flag.String("data", "./data", "directory for config.yml, profile.yml, and sqlite database")
	webUIDir := flag.String("webui", "", "optional external directory containing built webui/dist assets")
	flag.Parse()

	logger := slog.New(slog.NewTextHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	if err := run(ctx, *dataDir, *webUIDir, logger); err != nil {
		logger.Error("peerbanhelper exited with error", "err", err)
		os.Exit(1)
	}
}

func run(ctx context.Context, dataDir, webUIDir string, logger *slog.Logger) error {
	runCtx, cancelRun := context.WithCancel(ctx)
	defer cancelRun()
	ctx = runCtx
	logBroker := web.NewLogBroker(300)

	mainCfg, err := config.LoadOrCreateMain(dataDir)
	if err != nil {
		return fmt.Errorf("load config.yml: %w", err)
	}
	profileCfg, err := config.LoadOrCreateProfile(dataDir)
	if err != nil {
		return fmt.Errorf("load profile.yml: %w", err)
	}

	dbPath := storage.ResolveSQLitePath(dataDir, mainCfg.Database.Path)
	store, err := storage.OpenSQLite(dbPath)
	if err != nil {
		return fmt.Errorf("open sqlite database: %w", err)
	}
	defer store.Close()

	if err := store.EnsureMonitoringSchema(ctx); err != nil {
		return fmt.Errorf("ensure monitoring schema: %w", err)
	}

	ipdbMgr := ipdb.NewManager(filepath.Join(dataDir, "geoip"))
	defer ipdbMgr.Close()
	_ = ipdbMgr.Load(
		filepath.Join(dataDir, "geoip", "GeoLite2-City.mmdb"),
		filepath.Join(dataDir, "geoip", "GeoLite2-ASN.mmdb"),
	)
	_ = ipdbMgr.LoadGeoCN(filepath.Join(dataDir, "geoip", "GeoCN.mmdb"))

	btnClient := btn.NewClient(mainCfg.BTN)
	pushDisp := push.NewDispatcher(mainCfg.Push)
	natMgr := nat.NewManager(mainCfg.AutoSTUN.Enabled)
	plusMgr := plus.NewManager(mainCfg.PBHPlusKey)

	dlManager := downloader.NewManager()
	defer dlManager.Close()
	dlManager.RegisterFactory("qbittorrent", qbittorrent.New)
	dlManager.RegisterFactory("qbittorrentee", qbittorrent.New)
	blocklistURL := strings.TrimRight(mainCfg.Server.Prefix, "/") + "/blocklist/p2p-plain-format"
	dlManager.RegisterFactory("transmission", func(cfg config.DownloaderSettings) (downloader.Downloader, error) {
		return transmission.New(cfg, blocklistURL)
	})
	dlManager.RegisterFactory("deluge", deluge.New)
	dlManager.RegisterFactory("biglybt", biglybt.New)
	dlManager.RegisterFactory("bitcomet", bitcomet.New)
	dlManager.RegisterFactory("aria2next", aria2next.New)

	if err := dlManager.LoadFromConfig(mainCfg.EffectiveDownloaders()); err != nil {
		return fmt.Errorf("load downloaders: %w", err)
	}

	var engineRef *banpipeline.Engine
	activePrefixes := func() []netip.Prefix {
		if engineRef == nil {
			return nil
		}
		_, prefixes := engineRef.BanList().Snapshot()
		return prefixes
	}

	rules, ipSubRule, peerNameSubRule, err := buildRules(dataDir, profileCfg, activePrefixes, btnClient, ipdbMgr, store)
	if err != nil {
		return fmt.Errorf("build rule modules: %w", err)
	}

	engine := banpipeline.NewEngine(
		logger,
		dlManager,
		store,
		profileCfg,
		rules,
		mainCfg.Persist.BanList,
		func(level, msg string) {
			logBroker.Publish(level, msg)
			logger.Info(msg, "level", level)
		},
	)
	engineRef = engine
	monSvc := monitor.NewService(store)
	engine.SetHooks(
		func(hctx context.Context, dlID string, t domain.Torrent, peers []domain.Peer) {
			_ = monSvc.OnPeersRetrieved(hctx, dlID, t, peers)
		},
		func(hctx context.Context, added []domain.BanMetadata) {
			if mainCfg.BTN.Enabled && len(added) > 0 {
				go func(bans []domain.BanMetadata) {
					_ = btnClient.SubmitBans(hctx, bans)
				}(added)
			}
			if len(pushDisp.List()) > 0 && len(added) > 0 {
				go func(n int) {
					_ = pushDisp.SendAll(hctx, "PeerBanHelper Ban Alert", fmt.Sprintf("Banned %d peer(s) in latest wave.", n))
				}(len(added))
			}
		},
		func(hctx context.Context, dlID string, uploaded, downloaded int64) {
			_ = monSvc.RecordTraffic(hctx, dlID, uploaded, downloaded)
		},
	)

	if err := engine.LoadPersistedBans(ctx); err != nil {
		logger.Warn("failed to load persisted bans", "err", err)
	}

	if ipSubRule != nil && ipSubRule.Enabled() && len(profileCfg.Module.IPBlackRuleList.Rules) > 0 {
		go func() {
			count, errs := ipSubRule.RefreshAll(ctx)
			logger.Info("IP rule subscription initial refresh", "entries", count, "errors", len(errs))
			interval := time.Duration(profileCfg.Module.IPBlackRuleList.CheckInterval) * time.Millisecond
			if interval <= 0 {
				interval = 24 * time.Hour
			}
			ticker := time.NewTicker(interval)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					c, e := ipSubRule.RefreshAll(ctx)
					logger.Info("IP rule subscription refreshed", "entries", c, "errors", len(e))
				}
			}
		}()
	}

	if peerNameSubRule != nil && peerNameSubRule.Enabled() && len(profileCfg.Module.PeerNameBlackRuleList.Rules) > 0 {
		go func() {
			count, errs := peerNameSubRule.RefreshAll(ctx)
			logger.Info("PeerName rule subscription initial refresh", "entries", count, "errors", len(errs))
			interval := time.Duration(profileCfg.Module.PeerNameBlackRuleList.CheckInterval) * time.Millisecond
			if interval <= 0 {
				interval = 4 * time.Hour
			}
			ticker := time.NewTicker(interval)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					c, e := peerNameSubRule.RefreshAll(ctx)
					logger.Info("PeerName rule subscription refreshed", "entries", c, "errors", len(e))
				}
			}
		}()
	}

	if mainCfg.Persist.BanLogsKeepDays > 0 || mainCfg.Persist.VacuumIntervalDay > 0 {
		go func() {
			ticker := time.NewTicker(24 * time.Hour)
			defer ticker.Stop()
			lastVacuum := time.Now()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					if mainCfg.Persist.BanLogsKeepDays > 0 {
						_ = store.CleanupOldRecords(ctx, time.Duration(mainCfg.Persist.BanLogsKeepDays)*24*time.Hour)
					}
					if mainCfg.Persist.VacuumIntervalDay > 0 && time.Since(lastVacuum) >= time.Duration(mainCfg.Persist.VacuumIntervalDay)*24*time.Hour {
						_ = store.Vacuum(ctx)
						lastVacuum = time.Now()
					}
				}
			}
		}()
	}

	if mainCfg.BTN.Enabled {
		go func() {
			if err := btnClient.SyncConfigAndRules(ctx); err != nil {
				logger.Warn("BTN initial sync failed", "err", err)
			}
			ticker := time.NewTicker(10 * time.Minute)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					_, _ = btnClient.CheckReconfigure(ctx)
					_ = btnClient.SyncConfigAndRules(ctx)
					_ = btnClient.SendHeartbeat(ctx)
					if swarm, err := store.ListTrackedSwarm(ctx, 500); err == nil && len(swarm) > 0 {
						payloads := make([]btn.SwarmPeerPayload, 0, len(swarm))
						for _, e := range swarm {
							payloads = append(payloads, btn.SwarmPeerPayload{
								IP: e.IP, Port: e.Port, TorrentID: e.InfoHash, TorrentSize: e.TorrentSize,
								Downloader: e.Downloader, DownloaderProg: e.DownloaderProgress,
								PeerID: e.PeerID, ClientName: e.ClientName, PeerProgress: e.PeerProgress,
								Uploaded: e.Uploaded, Downloaded: e.Downloaded, LastFlags: e.LastFlags,
								FirstTimeSeen: e.FirstTimeSeen, LastTimeSeen: e.LastTimeSeen,
							})
						}
						_ = btnClient.SubmitSwarm(ctx, payloads)
					}
				}
			}
		}()
	}

	go engine.Run(ctx)

	webServer := web.NewServer(mainCfg, dataDir, dlManager, engine, store, logBroker, web.OptionalServices{
		BTN:       btnClient,
		Push:      pushDisp,
		NAT:       natMgr,
		Plus:      plusMgr,
		Lab:       lab.NewLaboratory("pbh-go", true),
		Tasks:     task.NewManager(),
		IPDB:      ipdbMgr,
		IPSubRule: ipSubRule,
		Profile:   profileCfg,
		OnReload: func() error {
			if newMain, err := config.LoadOrCreateMain(dataDir); err == nil {
				*mainCfg = *newMain
			}
			if newProf, err := config.LoadOrCreateProfile(dataDir); err == nil {
				if newRules, newSub, newPeerSub, rerr := buildRules(dataDir, newProf, activePrefixes, btnClient, ipdbMgr, store); rerr == nil {
					engine.ReloadProfile(newProf, newRules)
					if newSub != nil && newSub.Enabled() {
						_, _ = newSub.RefreshAll(ctx)
					}
					if newPeerSub != nil && newPeerSub.Enabled() {
						_, _ = newPeerSub.RefreshAll(ctx)
					}
				}
			}
			return nil
		},
		OnShutdown: cancelRun,
		WebUIDir:   webUIDir,
	})
	addr := fmt.Sprintf("%s:%d", mainCfg.Server.Address, mainCfg.Server.HTTP)
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("listen %s: %w", addr, err)
	}
	httpSrv := &http.Server{
		Handler:           webServer.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("PeerBanHelper-Go listening", "addr", ln.Addr().String())
		if err := httpSrv.Serve(ln); err != nil && err != http.ErrServerClosed {
			errCh <- err
		}
		close(errCh)
	}()

	select {
	case <-ctx.Done():
		logger.Info("Shutting down PeerBanHelper-Go...")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(shutdownCtx)
		return nil
	case err := <-errCh:
		return err
	}
}

type pcbStoreAdapter struct {
	store *storage.Store
}

func (a pcbStoreAdapter) SavePCBState(ctx context.Context, rng, torrentID, downloader string, progress float64, uploaded, tracking int64, rewind, diff int, firstSeen, lastSeen, banDelayEnd, fastTestAt, completed int64) error {
	if a.store == nil {
		return nil
	}
	return a.store.UpsertPCBRange(ctx, storage.PCBRangeRecord{
		Range:                    rng,
		TorrentID:                torrentID,
		Downloader:               downloader,
		LastReportProgress:       progress,
		LastReportUploaded:       uploaded,
		TrackingUploadedIncrease: tracking,
		RewindCounter:            rewind,
		ProgressDifferenceCounter: diff,
		FirstTimeSeen:            firstSeen,
		LastTimeSeen:             lastSeen,
		BanDelayWindowEndAt:      banDelayEnd,
		FastPCBTestExecuteAt:     fastTestAt,
		LastTorrentCompletedSize: completed,
	})
}

func buildRules(dataDir string, profile *config.ProfileConfig, activePrefixes func() []netip.Prefix, btnClient *btn.Client, ipdbMgr *ipdb.Manager, store *storage.Store) ([]rule.RuleModule, *rule.IPBlackRuleList, *rule.PeerNameBlackRuleList, error) {
	globalDur := profile.GlobalBanDuration()
	peerID, err := rule.NewPeerIDBlacklist(profile.Module.PeerIDBlacklist, globalDur)
	if err != nil {
		return nil, nil, nil, err
	}
	clientName, err := rule.NewClientNameBlacklist(profile.Module.ClientNameBlacklist, globalDur)
	if err != nil {
		return nil, nil, nil, err
	}
	ipBlack := rule.NewIPBlackList(profile.Module.IPBlackList, globalDur)
	ipBlack.SetIPDB(ipdbMgr)
	peerNameSub := rule.NewPeerNameBlackRuleList(profile.Module.PeerNameBlackRuleList, globalDur)
	ipSub := rule.NewIPBlackRuleList(profile.Module.IPBlackRuleList, globalDur)
	pcb := rule.NewProgressCheatBlocker(profile.Module.ProgressCheatBlocker, globalDur)
	if store != nil {
		pcb.SetStore(pcbStoreAdapter{store: store})
	}
	multiDial := rule.NewMultiDialingBlocker(profile.Module.MultiDialingBlocker, globalDur)
	autoRange := rule.NewAutoRangeBan(profile.Module.AutoRangeBan, globalDur, activePrefixes)
	idleDos := rule.NewIdleConnectionDosProtection(profile.Module.IdleConnectionDosProtection, globalDur)
	antiVampire := rule.NewAntiVampire(profile.Module.AntiVampire, globalDur)
	exprRule, err := rule.NewExpressionRule(profile.Module.ExpressionRule, globalDur)
	if err != nil {
		return nil, nil, nil, err
	}
	if dataDir != "" {
		_ = exprRule.LoadScriptsFromDir(filepath.Join(dataDir, "scripts"))
	}
	btnRule := btn.NewOnlineRule(btnClient, globalDur)

	mods := []rule.RuleModule{
		peerID,
		clientName,
		ipBlack,
		ipSub,
		pcb,
		multiDial,
		autoRange,
		idleDos,
		antiVampire,
		exprRule,
		peerNameSub,
		btnRule,
	}
	if profile.Module.PTRBlacklist.Enabled {
		ptrRule, err := rule.NewPTRBlacklist(profile.Module.PTRBlacklist, globalDur, nil)
		if err != nil {
			return nil, nil, nil, err
		}
		mods = append(mods, ptrRule)
	}
	return mods, ipSub, peerNameSub, nil
}
