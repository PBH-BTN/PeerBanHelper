package com.ghostchu.peerbanhelper;

import com.ghostchu.peerbanhelper.alert.AlertLevel;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.banpipeline.DigestionSession;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerImpl;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.bittorrent.torrent.TorrentImpl;
import com.ghostchu.peerbanhelper.databasent.service.BanListService;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderLastStatus;
import com.ghostchu.peerbanhelper.downloader.DownloaderLoginResult;
import com.ghostchu.peerbanhelper.downloader.DownloaderManagerImpl;
import com.ghostchu.peerbanhelper.event.banwave.LivePeersUpdatedEvent;
import com.ghostchu.peerbanhelper.event.banwave.PeerBanEvent;
import com.ghostchu.peerbanhelper.event.banwave.PeerUnbanEvent;
import com.ghostchu.peerbanhelper.exchange.ExchangeMap;
import com.ghostchu.peerbanhelper.metric.BasicMetrics;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.CheckResults;
import com.ghostchu.peerbanhelper.module.ModuleManagerImpl;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.*;
import com.ghostchu.peerbanhelper.util.dns.DNSLookup;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.wrapper.BanMetadata;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.ghostchu.peerbanhelper.wrapper.PeerMetadata;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import com.spotify.futures.CompletableFutures;
import inet.ipaddr.IPAddress;
import inet.ipaddr.format.util.AssociativeAddressTrie;
import inet.ipaddr.format.util.DualIPv4v6AssociativeTries;
import inet.ipaddr.format.util.DualIPv4v6Tries;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.event.Level;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
@Component
public final class DownloaderServerImpl implements Reloadable, AutoCloseable, DownloaderServer {
    @Getter
    private final DualIPv4v6Tries ignoreAddresses = new DualIPv4v6Tries();
    private final Lock banWaveLock = new ReentrantLock();
    private final BanList banList;
    private final Deque<ScheduledBanListOperation> scheduledBanListOperations = new ConcurrentLinkedDeque<>();
    private final DownloaderManagerImpl downloaderManager;
    private final BasicMetrics metrics;
    private final ModuleManagerImpl moduleManager;
    @Getter
    private long banDuration;
    private volatile Map<Downloader, List<BanDetail>> LIVE_PEERS = Collections.synchronizedMap(new HashMap<>());
    @Getter
    private boolean hideFinishLogs;
    private static final long BANLIST_SAVE_INTERVAL = 60 * 60 * 1000;
    @Getter
    private final AtomicBoolean needReApplyBanList = new AtomicBoolean();
    private final DuplicateBanTracker duplicateBanTracker = new DuplicateBanTracker();
    private final ConcurrentHashMap<IPAddress, Set<String>> submittedRawIps = new ConcurrentHashMap<>();
    private final Set<IPAddress> pendingSideEffectIps = ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService BAN_WAVE_SERVICE;
    private WatchDog banWaveWatchDog;
    private final BanListService banListDao;
    private final DNSLookup dnsLookup;
    private final Laboratory laboratory;
    @Getter
    private boolean globalPaused = false;
    private final AlertManager alertManager;
    private final ExecutorService mainWorkStealingService = Executors.newWorkStealingPool();
    private final ExecutorService scheduleEnergy = Executors.newWorkStealingPool(Math.clamp(Runtime.getRuntime().availableProcessors(), ExternalSwitch.parseInt("pbh.digestSession.scheduleEnergy.min", 2), ExternalSwitch.parseInt("pbh.digestSession.scheduleEnergy.max", 4)));
    private final ExecutorService digestEnergyCompute = Executors.newWorkStealingPool(Math.clamp(Runtime.getRuntime().availableProcessors() / 2, ExternalSwitch.parseInt("pbh.digestSession.digestEnergyCompute.min", 2), ExternalSwitch.parseInt("pbh.digestSession.digestEnergyCompute.max", 8)));
    private final ExecutorService digestEnergyIO = Executors.newVirtualThreadPerTaskExecutor();


    public DownloaderServerImpl(BanList banList, DownloaderManagerImpl downloaderManager,
                                @Qualifier("persistMetrics") BasicMetrics metrics,
                                ModuleManagerImpl moduleManager, BanListService banListDao,
                                DNSLookup dnsLookup, Laboratory laboratory,
                                AlertManager alertManager) {
        this.banList = banList;
        this.downloaderManager = downloaderManager;
        this.metrics = metrics;
        this.banListDao = banListDao;
        this.dnsLookup = dnsLookup;
        this.moduleManager = moduleManager;
        this.laboratory = laboratory;
        this.alertManager = alertManager;
        Main.getReloadManager().register(this);
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        load();
        return Reloadable.super.reloadModule();
    }

    public void load() {
        this.banDuration = Main.getProfileConfig().getLong("ban-duration");
        this.hideFinishLogs = Main.getMainConfig().getBoolean("logger.hide-finish-log");
        Main.getProfileConfig().getStringList("ignore-peers-from-addresses").forEach(ip -> {
            IPAddress ignored = IPAddressUtil.getIPAddress(ip);
            ignoreAddresses.add(ignored);
        });
        CompletableFuture.runAsync(this::reApplyBanListForDownloaders);
        unbanWhitelistedPeers();
        registerTimer();
    }


    @Override
    public void close() {
        if (BAN_WAVE_SERVICE != null) {
            BAN_WAVE_SERVICE.shutdown();
        }
        if (banWaveWatchDog != null) {
            banWaveWatchDog.close();
        }
        this.metrics.close();
        saveBanList();
    }

    private void unbanWhitelistedPeers() {
        List<IPAddress> list = new ArrayList<>();
        banList.forEach((addr, meta) -> {
                    var node = ignoreAddresses.elementsContaining(addr);
                    if (node != null) {
                        list.add(addr);
                    }
                }
        );
        list.forEach(this::scheduleUnBanPeer);
    }

    public void loadBanListToMemory() {
        if (!Main.getMainConfig().getBoolean("persist.banlist")) {
            return;
        }
        this.banList.reset();
        this.submittedRawIps.clear();
        this.pendingSideEffectIps.clear();
        try {
            Map<IPAddress, BanMetadata> data = banListDao.readBanList();
            this.banList.addAll(data);
            data.forEach((ip, meta) -> {
                if (ip != null && meta != null && meta.getPeer() != null) {
                    recordSubmittedRawIp(ip.toPrefixBlock(), meta.getPeer().getRawIp());
                }
            });
            log.info(tlUI(Lang.LOAD_BANLIST_FROM_FILE, data.size()));
        } catch (Exception e) {
            log.error(tlUI(Lang.ERR_UPDATE_BAN_LIST), e);
        }
    }

    private void saveBanList() {
        if (!Main.getMainConfig().getBoolean("persist.banlist")) {
            return;
        }
        try {
            int count = banListDao.saveBanList(banList);
            log.info(tlUI(Lang.SAVED_BANLIST, count));
        } catch (Exception e) {
            log.error(tlUI(Lang.SAVE_BANLIST_FAILED), e);
        }
    }

    /**
     * 启动新的一轮封禁序列
     */
    public void banWave() {
        try {
            if (!banWaveLock.tryLock(3, TimeUnit.SECONDS)) {
                return;
            }
            if (isGlobalPaused()) {
                if (needReApplyBanList.get()) {
                    reApplyBanListForDownloaders();
                }
                return;
            }
            banWaveWatchDog.setLastOperation("Ban wave - start", false);
            long startTimer = System.currentTimeMillis();
            // 重置所有下载器状态为健康，这样后面失败就会对其降级
            banWaveWatchDog.setLastOperation("Reset last status", false);
            // 声明基本集合
            // 执行计划任务
            banWaveWatchDog.setLastOperation("Run scheduled tasks", true);
            downloaderManager.forEach(Downloader::runScheduleTasks);
            // 被解除封禁的对等体列表
            banWaveWatchDog.setLastOperation("Remove expired bans", false);
            Collection<BanMetadata> unbannedPeers = removeExpiredBans();
            Collection<BanMetadata> bannedPeers = new CopyOnWriteArrayList<>();
            Pair<Map<Downloader, List<BanDetail>>, DigestionSession.ProcessingStatistics> sessionResult;
            try (DigestionSession session = new DigestionSession(downloaderManager, this, moduleManager, alertManager, scheduleEnergy, digestEnergyCompute, digestEnergyIO)) {
                // 被新封禁的对等体列表
                banWaveWatchDog.setLastOperation("Running Prey Digestion Pipeline", true);
                sessionResult = session.runBanWave(banWaveWatchDog);
            }
            Map<Downloader, List<BanDetail>> downloaderBanDetailMap = sessionResult.getKey();
            // 处理计划操作
            int scheduled = 0;
            List<ScheduledPeerBanning> scheduledBannings = new ArrayList<>();
            while (!scheduledBanListOperations.isEmpty()) {
                ScheduledBanListOperation ops = scheduledBanListOperations.poll();
                scheduled++;
                if (ops.ban()) {
                    scheduledBannings.add((ScheduledPeerBanning) ops.object());
                } else {
                    var address = (PeerAddress) ops.object();
                    BanMetadata banMetadata = banList.get(address);
                    if (banMetadata != null) {
                        unbannedPeers.add(banMetadata);
                    }
                }
            }

            if (scheduled > 0) {
                log.info(tlUI(Lang.SCHEDULED_OPERATIONS, scheduled));
            }
            // 添加被封禁的 Peers 到封禁列表中
            banWaveWatchDog.setLastOperation("Add banned peers into banlist", false);
            var banListBeforeWave = banList.copy();
            downloaderBanDetailMap.forEach((downloader, details) -> {
                try {
                    details.stream().map(detail -> CompletableFuture.runAsync(() -> {
                        try {
                            processBanDetail(downloader, banListBeforeWave, detail, null, false, bannedPeers);
                        } catch (Exception e) {
                            log.error(tlUI(Lang.BAN_PEER_EXCEPTION), e);
                        }
                    }, mainWorkStealingService)).collect(CompletableFutures.joinList()).join();
                } catch (Exception e) {
                    log.error(tlUI(Lang.UNABLE_COMPLETE_PEER_BAN_TASK), e);
                }
            });
            for (ScheduledPeerBanning banning : scheduledBannings) {
                try {
                    processBanDetail(banning.downloader(), banListBeforeWave, banning.detail(), banning.presetMetadata(), banning.forceOverride(), bannedPeers);
                } catch (Exception e) {
                    log.error(tlUI(Lang.BAN_PEER_EXCEPTION), e);
                }
            }
            duplicateBanTracker.finishWave(downloaderManager.stream().map(Downloader::getId).toList());
            banWaveWatchDog.setLastOperation("Apply banlist", true);
            // 如果需要，则应用更改封禁列表到下载器
            if (!needReApplyBanList.get()) {
                downloaderManager.stream().map(downloader -> CompletableFuture.runAsync(() -> {
                    boolean reApplyDownloader = duplicateBanTracker.shouldReApplyNow(downloader.getId());
                    if (reApplyDownloader) {
                        log.info(tlUI(Lang.APPLYING_DOWNLOADER_FULL_BANLIST, downloader.getName()));
                        if (updateDownloader(downloader, true, null, null, true)) {
                            duplicateBanTracker.recordReApplySuccess(downloader.getId());
                        }
                    } else {
                        updateDownloader(downloader, !bannedPeers.isEmpty() || !unbannedPeers.isEmpty(), bannedPeers, unbannedPeers, false);
                    }
                }, mainWorkStealingService)).collect(CompletableFutures.joinList()).join();
            } else {
                log.info(tlUI(Lang.APPLYING_FULL_BANLIST_TO_DOWNLOADER));
                downloaderManager.stream().map(downloader -> CompletableFuture.runAsync(() -> {
                    if (updateDownloader(downloader, true, null, null, true)) {
                        duplicateBanTracker.markFullReApplied(downloader.getId());
                    }
                }, mainWorkStealingService)).collect(CompletableFutures.joinList()).join();
                needReApplyBanList.set(false);
            }
            if (!hideFinishLogs && !downloaderManager.isEmpty()) {
                long downloadersCount = sessionResult.getValue().downloaders();
                long torrentsCount = sessionResult.getValue().torrents();
                long peersCount = sessionResult.getValue().peers();
                log.info(tlUI(Lang.BAN_WAVE_CHECK_COMPLETED, downloadersCount, torrentsCount, peersCount, bannedPeers.size(), unbannedPeers.size(), System.currentTimeMillis() - startTimer));
            }
            banWaveWatchDog.setLastOperation("Completed", false);
        } catch (InterruptedException e) {
            log.error("Thread interrupted");
            Thread.currentThread().interrupt();
        } catch (Throwable throwable) {
            log.error(tlUI(Lang.UNABLE_COMPLETE_SCHEDULE_TASKS), throwable);
        } finally {
            banWaveWatchDog.feed();
            metrics.recordCheck();
            banWaveLock.unlock();
        }
    }

    private void reApplyBanListForDownloaders() {
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            downloaderManager.forEach(downloader -> futures.add(CompletableFuture.runAsync(() -> {
                if (downloader.login().success()) {
                    downloader.setBanList(banList.copyKeySet(), null, null, true);
                }
            })));
            CompletableFutures.allAsList(futures).join();
        } catch (Exception e) {
            log.error("Error re-applying ban list for downloaders", e);
        }
    }

    public void updateLivePeers(Map<Downloader, List<BanDetail>> peers) {
        Map<Downloader, List<BanDetail>> snapshot = new HashMap<>();
        Map<PeerAddress, List<PeerMetadata>> peersByAddress = new HashMap<>();
        peers.forEach((downloader, details) -> {
            var snapshotDetails = List.copyOf(details);
            snapshot.put(downloader, snapshotDetails);
            var downloaderInfo = downloaderManager.getDownloadInfo(downloader);
            for (var detail : snapshotDetails) {
                var peer = detail.peer();
                peersByAddress.computeIfAbsent(peer.getPeerAddress(), ignored -> new ArrayList<>())
                        .add(new PeerMetadata(downloaderInfo, detail.torrent(), peer));
            }
        });
        LIVE_PEERS = Map.copyOf(snapshot);
        Main.getEventBus().post(new LivePeersUpdatedEvent(Map.copyOf(peersByAddress)));
    }


    /**
     * 如果需要，则更新下载器的封禁列表
     * 对于 Transmission 等下载器来说，传递 needToRelaunch 会重启对应 Torrent
     *
     * @param downloader    要操作的下载器
     * @param updateBanList 是否需要从 BAN_LIST 常量更新封禁列表到下载器
     */
    public boolean updateDownloader(@NotNull Downloader downloader, boolean updateBanList, @Nullable Collection<BanMetadata> added, @Nullable Collection<BanMetadata> removed, boolean applyFullList) {
        if (!updateBanList) return true;
        try {
            var loginResult = downloader.login();
            if (!loginResult.success()) {
                if (loginResult.status() != DownloaderLoginResult.Status.PAUSED) {
                    log.error(tlUI(Lang.ERR_CLIENT_LOGIN_FAILURE_SKIP, downloader.getName(), downloader.getEndpoint(), tlUI(loginResult.message())));
                    downloader.setLastStatus(DownloaderLastStatus.ERROR, loginResult.message());
                }
                return false;
            } else {
                downloader.setLastStatus(DownloaderLastStatus.HEALTHY, loginResult.message());
            }
            downloader.setBanList(banList.copyKeySet(), added, removed, applyFullList);
            return true;
        } catch (Throwable th) {
            log.error(tlUI(Lang.ERR_UPDATE_BAN_LIST, downloader.getName(), downloader.getEndpoint()), th);
            downloader.setLastStatus(DownloaderLastStatus.ERROR, new TranslationComponent(Lang.STATUS_TEXT_EXCEPTION, th.getClass().getName() + ": " + th.getMessage()));
            return false;
        }
    }

    /**
     * 移除过期的封禁
     *
     * @return 当封禁条目过期时，移除它们（解封禁）
     */
    public Collection<BanMetadata> removeExpiredBans() {
        List<IPAddress> removeBan = new ArrayList<>();
        List<BanMetadata> metadata = new ArrayList<>();
        banList.forEach((key, v) -> {
            if (v == null || v.getUnbanAt() == null || OffsetDateTime.now().isAfter(v.getUnbanAt())) {
                removeBan.add(key);
                if (v != null) { // NPE bug
                    metadata.add(v);
                }
            }
        });
        unbanPeers(removeBan);
        long normalUnbanCount = metadata.stream().filter(meta -> !meta.isBanForDisconnect()).count();
        if (normalUnbanCount > 0) {
            log.info(tlUI(Lang.PEER_UNBAN_WAVE, normalUnbanCount));
        }
        return metadata;
    }

    private void processBanDetail(@NotNull Downloader downloader,
                                  @NotNull DualIPv4v6AssociativeTries<BanMetadata> banListBeforeWave,
                                  @NotNull BanDetail detail,
                                  @Nullable BanMetadata presetMetadata,
                                  boolean forceOverride,
                                  @NotNull Collection<BanMetadata> bannedPeers) {
        var result = detail.result();
        BanMetadata banMetadata;
        boolean logBan;
        if (presetMetadata != null) {
            banMetadata = presetMetadata;
            logBan = !presetMetadata.isBanForDisconnect();
        } else {
            if (result.action() != PeerAction.BAN
                    && result.action() != PeerAction.BAN_PERMISSIVE
                    && result.action() != PeerAction.BAN_FOR_DISCONNECT) {
                return;
            }
            long actualBanDuration = banDuration;
            if (detail.banDuration() > 0) {
                actualBanDuration = detail.banDuration();
            }
            banMetadata = new BanMetadata(result.moduleContext().getName(),
                    UUID.randomUUID().toString().replace("-", ""),
                    downloaderManager.getDownloadInfo(downloader.getId()),
                    OffsetDateTime.now(), OffsetDateTime.now().plus(actualBanDuration, ChronoUnit.MILLIS),
                    result.action() == PeerAction.BAN_FOR_DISCONNECT,
                    result.action().isExcludeFromReport(),
                    result.action().isExcludeFromDisplay(),
                    detail.torrent(), detail.peer(), result.rule(), result.reason(), result.structuredData());
            logBan = result.action() != PeerAction.BAN_FOR_DISCONNECT;
        }
        BanOutcome outcome = banPeer(downloader, banListBeforeWave, banMetadata, detail.torrent(), detail.peer(), forceOverride);
        if (outcome == BanOutcome.COMMITTED || outcome == BanOutcome.INCREMENT_RAW_IP_ONLY) {
            bannedPeers.add(banMetadata);
        }
        if (outcome == BanOutcome.COMMITTED && logBan) {
            log.info(tlUI(Lang.BAN_PEER,
                    detail.peer().getPeerAddress(),
                    detail.peer().getPeerId(),
                    detail.peer().getClientName(),
                    detail.peer().getProgress(),
                    detail.peer().getUploaded(),
                    detail.peer().getDownloaded(),
                    detail.torrent().getName(),
                    tlUI(banMetadata.getDescription())));
        }
    }

    /**
     * 以指定元数据封禁一个特定的对等体
     *
     * @param downloader        触发封禁的下载器
     * @param banListBeforeWave 本轮开始前的 BanList 快照，用于区分跨轮次重复封禁与同轮次并发命中
     * @param banMetadata       封禁元数据
     * @param torrentObj        种子对象
     * @param peer              对等体对象
     * @param forceOverride     是否强制覆盖已有的封禁元数据（如显式手动封禁）
     * @return 本次封禁处理结果
     */
    private BanOutcome banPeer(@Nullable Downloader downloader,
                               @NotNull DualIPv4v6AssociativeTries<BanMetadata> banListBeforeWave,
                               @NotNull BanMetadata banMetadata,
                               @NotNull Torrent torrentObj,
                               @NotNull Peer peer,
                               boolean forceOverride) {
        IPAddress prefixBlock = peer.getPeerAddress().getAddress().toPrefixBlock();
        String rawIp = banMetadata.getPeer() != null ? banMetadata.getPeer().getRawIp() : peer.getPeerAddress().getDownloaderRawIp();
        boolean manualOverride = forceOverride
                || (banMetadata.getStructuredData() != null && "manually".equals(banMetadata.getStructuredData().get("type")));
        boolean existedBeforeWave = banListBeforeWave.elementContains(peer.getPeerAddress().getAddress());
        BanMetadata existing = banList.addOrReplaceIf(
                peer.getPeerAddress(),
                banMetadata,
                old -> manualOverride || (old.isBanForDisconnect() && !banMetadata.isBanForDisconnect())
        );
        if (existing != null) {
            if (pendingSideEffectIps.remove(prefixBlock)) {
                runBanSideEffects(prefixBlock, existing, torrentObj, peer);
            }
            if (recordSubmittedRawIp(prefixBlock, rawIp)) {
                return BanOutcome.INCREMENT_RAW_IP_ONLY;
            }
            if (existedBeforeWave) {
                if (downloader != null) {
                    var dupResult = duplicateBanTracker.recordDuplicate(downloader.getId(), peer.getPeerAddress().getIp());
                    if (dupResult.firstHitInWave()) {
                        if (dupResult.suppressErrorLog()) {
                            log.debug(tlUI(Lang.DUPLICATE_BAN, banMetadata));
                        } else {
                            log.warn(tlUI(Lang.DUPLICATE_BAN, banMetadata));
                        }
                    }
                    if (dupResult.shouldAlert()) {
                        alertManager.publishAlert(
                                true,
                                AlertLevel.WARN,
                                "downloader-ban-ineffective-" + downloader.getId(),
                                new TranslationComponent(Lang.DOWNLOADER_BAN_INEFFECTIVE_ALERT_TITLE, downloader.getName()),
                                new TranslationComponent(Lang.DOWNLOADER_BAN_INEFFECTIVE_ALERT_DESCRIPTION, downloader.getName(), peer.getPeerAddress().getIp(), dupResult.consecutiveHits())
                        );
                    }
                } else {
                    log.warn(tlUI(Lang.DUPLICATE_BAN, banMetadata));
                    needReApplyBanList.set(true);
                }
            }
            return BanOutcome.DUPLICATE_IGNORED;
        }
        recordSubmittedRawIp(prefixBlock, rawIp);
        runBanSideEffects(prefixBlock, banMetadata, torrentObj, peer);
        return BanOutcome.COMMITTED;
    }

    private void runBanSideEffects(@NotNull IPAddress prefixBlock,
                                   @NotNull BanMetadata banMetadata,
                                   @NotNull Torrent torrentObj,
                                   @NotNull Peer peer) {
        try {
            metrics.recordPeerBan(peer.getPeerAddress().getAddress(), banMetadata);
            banMetadata.setReverseLookup("N/A");
            if (Main.getMainConfig().getBoolean("lookup.dns-reverse-lookup")) {
                dnsLookup.ptr(peer.getPeerAddress().getAddress().toReverseDNSLookupString()).thenAccept(hostName -> {
                    if (hostName.isPresent()) {
                        if (!peer.getPeerAddress().getIp().equals(hostName.get())) {
                            banMetadata.setReverseLookup(hostName.get());
                        }
                    }
                });
            }
            Main.getEventBus().post(new PeerBanEvent(peer.getPeerAddress(), banMetadata, torrentObj, peer));
            pendingSideEffectIps.remove(prefixBlock);
        } catch (Throwable th) {
            pendingSideEffectIps.add(prefixBlock);
            log.error(tlUI(Lang.BAN_PEER_EXCEPTION), th);
        }
    }

    private boolean recordSubmittedRawIp(@NotNull IPAddress prefixBlock, @Nullable String rawIp) {
        if (rawIp == null || rawIp.isEmpty()) {
            return false;
        }
        return submittedRawIps.computeIfAbsent(prefixBlock, ignored -> ConcurrentHashMap.newKeySet()).add(rawIp);
    }

    @Override
    public void scheduleBanPeerNoAssign(@NotNull BanMetadata banMetadata, @NotNull Torrent torrent, @NotNull Peer peer) {
        Downloader downloader = downloaderManager.stream().filter(d -> d.getId().equals(banMetadata.getDownloader().id()))
                .findFirst().orElseThrow();
        scheduledBanListOperations.add(new ScheduledBanListOperation(true, new ScheduledPeerBanning(
                downloader,
                new BanDetail(torrent,
                        peer,
                        CheckResults.of(new CheckResult(getClass(), PeerAction.BAN, banDuration,
                                new TranslationComponent(Lang.PEER_BAN_USER_OPERATE_TITLE),
                                new TranslationComponent(Lang.PEER_BAN_USER_OPERATE_DESCRIPTION),
                                StructuredData.create().add("type", "manually"))
                        )),
                banMetadata,
                true
        )));
    }

    @Override
    public void scheduleBanPeerNoAssign(@NotNull PeerAddress addr) {
        String mockTorrentHash = "00000000000000000000";
        Torrent torrent = new TorrentImpl(mockTorrentHash, "User Operation", mockTorrentHash, 0, 0, 0.0d, 0, 0, false);
        Peer peer = new PeerImpl(addr,
                "-USROPS-".getBytes(StandardCharsets.ISO_8859_1),
                "User Operation",
                0, 0, 0, 0, 0, null, false);
        long yearPlus100 = 100L * 365 * 24 * 60 * 60 * 1000;
        scheduledBanListOperations.add(new ScheduledBanListOperation(true, new ScheduledPeerBanning(
                downloaderManager.getDownloaders().getFirst(),
                new BanDetail(torrent,
                        peer,
                        CheckResults.of(new CheckResult(getClass(), PeerAction.BAN, yearPlus100,
                                new TranslationComponent(Lang.PEER_BAN_USER_OPERATE_TITLE),
                                new TranslationComponent(Lang.PEER_BAN_USER_OPERATE_DESCRIPTION, addr),
                                StructuredData.create().add("type", "manually").add("ip", addr)))
                ),
                null,
                true
        )));
    }

    @Override
    public void scheduleUnBanPeer(@NotNull PeerAddress peer) {
        unbanPeers(List.of(peer.getAddress()));
        scheduledBanListOperations.add(new ScheduledBanListOperation(false, peer));
    }

    @Override
    public void scheduleUnBanPeer(@NotNull IPAddress peer) {
        unbanPeers(List.of(peer));
        scheduledBanListOperations.add(new ScheduledBanListOperation(false, new PeerAddress(peer.toCompressedString(), 0, peer.toCompressedString())));
    }


    private void clearSubmissionState(IPAddress block) {
        if (block.isMultiple()) {
            submittedRawIps.keySet().removeIf(block::contains);
            pendingSideEffectIps.removeIf(block::contains);
        } else {
            submittedRawIps.remove(block);
            pendingSideEffectIps.remove(block);
        }
    }

    /**
     * 解除一个指定对等体
     *
     * @param addresses 对等体 IP 地址
     * @return 此对等体的封禁元数据；返回 null 代表此对等体没有被封禁
     */
    private List<AssociativeAddressTrie.@Nullable AssociativeTrieNode<? extends IPAddress, BanMetadata>> unbanPeers(List<IPAddress> addresses) {
        List<AssociativeAddressTrie.@Nullable AssociativeTrieNode<? extends IPAddress, BanMetadata>> unbanned = new ArrayList<>();
        for (IPAddress address : addresses) {
            IPAddress prefixBlock = address.toPrefixBlock();
            clearSubmissionState(prefixBlock);
            var meta = banList.remove(address);
            if (meta != null) {
                IPAddress removedRoot = meta.getKey().toPrefixBlock();
                if (!removedRoot.equals(prefixBlock)) {
                    clearSubmissionState(removedRoot);
                }
                unbanned.add(meta);
            }
        }
        Map<IPAddress, BanMetadata> metadata = unbanned.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(
                        AssociativeAddressTrie.AssociativeTrieNode::getKey,
                        AssociativeAddressTrie.AssociativeTrieNode::getValue
                ));
        if (!metadata.isEmpty()) {
            Main.getEventBus().post(new PeerUnbanEvent(metadata));
        }
        if (!unbanned.isEmpty()) {
            unbanned.forEach(node -> metrics.recordPeerUnban(node.getKey(), node.getValue()));
        }
        return unbanned;
    }

    @Override
    public Map<Downloader, List<BanDetail>> getLivePeersSnapshot() {
        return LIVE_PEERS;
    }


    private void registerTimer() {
        CommonUtil.getScheduler().scheduleWithFixedDelay(this::saveBanList, 10 * 1000, BANLIST_SAVE_INTERVAL, TimeUnit.MILLISECONDS);
        if (this.banWaveWatchDog != null) {
            this.banWaveWatchDog.close();
        }
        this.banWaveWatchDog = new WatchDog("BanWave Thread", Main.getProfileConfig().getLong("check-interval", 5000) + (1000 * 60), this::watchDogHungry, null);
        registerBanWaveTimer();
        this.banWaveWatchDog.start();
    }

    private void registerBanWaveTimer() {
        if (BAN_WAVE_SERVICE != null && (!BAN_WAVE_SERVICE.isShutdown() || !BAN_WAVE_SERVICE.isTerminated())) {
            BAN_WAVE_SERVICE.shutdownNow();
        }
        BAN_WAVE_SERVICE = Executors.newScheduledThreadPool(1, r -> {
            Thread thread = new Thread(r);
            thread.setName("Ban Wave");
            thread.setDaemon(true);
            return thread;
        });
        BAN_WAVE_SERVICE.scheduleWithFixedDelay(this::banWave, 1, Main.getProfileConfig().getLong("check-interval", 5000), TimeUnit.MILLISECONDS);
    }

    @Override
    public @NotNull BanList getBanList() {
        return banList;
    }

    private void watchDogHungry() {
        log.error(MiscUtil.getAllThreadTrace());
        registerBanWaveTimer();
        Main.getGuiManager().createNotification(Level.WARN, tlUI(Lang.BAN_WAVE_WATCH_DOG_TITLE), tlUI(Lang.BAN_WAVE_WATCH_DOG_DESCRIPTION));
    }


    @Override
    public void setGlobalPaused(boolean globalPaused) {
        this.globalPaused = globalPaused;
        if (globalPaused) {
            ExchangeMap.GUI_DISPLAY_FLAGS.add(new ExchangeMap.DisplayFlag("global-paused", 20, tlUI(Lang.STATUS_BAR_GLOBAL_PAUSED)));
        } else {
            ExchangeMap.GUI_DISPLAY_FLAGS.removeIf(f -> "global-paused".equals(f.getId()));
        }
    }


    public record BanDetail(
            Torrent torrent,
            Peer peer,
            CheckResults results
    ) {

        public CheckResult result() {
            return results.worstest();
        }

        public long banDuration() {
            return result().duration();
        }
    }

    public record ScheduledPeerBanning(
            Downloader downloader,
            BanDetail detail,
            @Nullable BanMetadata presetMetadata,
            boolean forceOverride
    ) {
        public ScheduledPeerBanning(Downloader downloader, BanDetail detail) {
            this(downloader, detail, null, false);
        }
    }

    enum BanOutcome {
        COMMITTED,
        INCREMENT_RAW_IP_ONLY,
        DUPLICATE_IGNORED
    }

    private record ScheduledBanListOperation(boolean ban, Object object) {
    }
}
