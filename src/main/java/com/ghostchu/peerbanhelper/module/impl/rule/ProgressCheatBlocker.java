package com.ghostchu.peerbanhelper.module.impl.rule;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

import com.ghostchu.peerbanhelper.BanList;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PCBAddressService;
import com.ghostchu.peerbanhelper.databasent.service.PCBRangeService;
import com.ghostchu.peerbanhelper.databasent.table.PCBAddressEntity;
import com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.event.banwave.PeerUnbanEvent;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.*;
import com.ghostchu.peerbanhelper.util.backgroundtask.BackgroundTaskManager;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.eventbus.Subscribe;
import com.google.gson.JsonObject;

import inet.ipaddr.IPAddress;

import io.javalin.http.Context;
import io.sentry.Sentry;

import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public final class ProgressCheatBlocker extends AbstractRuleFeatureModule implements Reloadable {
    private final PBHCache<@NotNull CacheKeyPrefix, @NotNull PCBRangeEntity> prefixCache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.pcb.prefix-cache-size", 1024),
            PCBRangeEntity::snapshot, this::batchFlushBackDatabasePrefix);
    private final PBHCache<@NotNull CacheKeyAddr, @NotNull PCBAddressEntity> addrCache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.pcb.address-cache-size", 1024),
            PCBAddressEntity::snapshot, this::batchFlushBackDatabaseAddr);
    private final Cache<@NotNull String, @NotNull Long> completedSizeHighWater = CacheBuilder.newBuilder()
            .maximumSize(4096)
            .expireAfterAccess(1, TimeUnit.DAYS)
            .build();
    private long torrentMinimumSize;
    private boolean blockExcessiveClients;
    private double excessiveThreshold;
    private double maximumDifference;
    private double rewindMaximumDifference;
    private int ipv4PrefixLength;
    private int ipv6PrefixLength;
    @Autowired
    private JavalinWebContainer webContainer;
    private long banDuration;
    @Autowired
    private PCBRangeService pcbRangeDao;
    @Autowired
    private PCBAddressService pcbAddressDao;
    private long persistDuration;
    private long maxWaitDuration;
    private long fastPcbTestBlockingDuration;
    private double fastPcbTestPercentage;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;
    @Autowired
    private BanList banList;
    private boolean blockAbnormalColdStart;
    private long blockAbnormalColdStartTorrentSizeLimit;
    private double blockAbnormalColdStartDetectionProgress;
    private long blockAbnormalColdStartDetectionSize;
    private double blockAbnormalColdStartMinimumProgress;


    @Override
    public @NotNull String getName() {
        return "Progress Cheat Blocker";
    }

    @Override
    public @NotNull String getConfigName() {
        return "progress-cheat-blocker";
    }

    @Override
    public void onEnable() {
        prefixCache.start();
        addrCache.start();
        registerScheduledTask(PBHCache.periodic(prefixCache::flushAll), 3, 3, TimeUnit.MINUTES);
        registerScheduledTask(PBHCache.periodic(addrCache::flushAll), 3, 3, TimeUnit.MINUTES);
        reloadConfig();
        webContainer
                .documentedRoutes()
                .get("/api/modules/" + getConfigName(), this::handleConfig, Role.USER_READ);
        registerCleanupTask(this::cleanDatabase, 8, TimeUnit.HOURS);
        Main.getReloadManager().register(this);
        Main.getEventBus().register(this);
    }


    @Subscribe
    public void onPeerUnBan(PeerUnbanEvent event) {
        var peers = event.getUnbannedPeers();
        record Unbanned(String torrent, InetAddress ip) {}
        var removed = new HashSet<Unbanned>();
        peers.forEach((addr, meta) -> {
            // A fast-test disconnect must keep its completion marker across reconnects.
            if (!meta.isBanForDisconnect()) {
                removed.add(new Unbanned(meta.getTorrent().getId(), addr.toInetAddress()));
            }
        });
        if (removed.isEmpty()) return;
        addrCache.discard(key -> removed.contains(new Unbanned(key.torrentId(), key.peerAddressIp())),
                () -> transactionTemplate.executeWithoutResult(_ -> removed.forEach(item ->
                        pcbAddressDao.deleteEntry(item.torrent(), item.ip()))));
        log.debug("Deleted unbanned peers");
    }

    private void cleanDatabase() {
        backgroundTaskManager.addTaskAsync(new FunctionalBackgroundTask(
                new TranslationComponent(Lang.MODULE_PCB_BGTASK_DELETING_EXPIRED_DATA),
                (task, callback) -> {
                    try {
                        log.info(tlUI(Lang.MODULE_PCB_DELETING_EXPIRED_DATA));
                        var ofd = OffsetDateTime.now().minus(persistDuration, ChronoUnit.MILLIS);
                        long deleted = 0;
                        deleted += pcbRangeDao.cleanupDatabase(ofd);
                        deleted += pcbAddressDao.cleanupDatabase(ofd);
                        log.info(tlUI(Lang.MODULE_PCB_DELETED_EXPIRED_DATA, deleted));
                    } catch (Throwable e) {
                        log.error("Unable to remove expired data from database", e);
                        Sentry.captureException(e);
                        throw e;
                    }
                }
        )).join();
    }

    @ApiOperation(
            summary = "Read progress-cheat thresholds",
            response = Object.class,
            tag = "Rules",
            responseSchema = HandleConfigResponseSchema.class)
    public void handleConfig(Context ctx) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("torrentMinimumSize", torrentMinimumSize);
        config.put("blockExcessiveClients", blockExcessiveClients);
        config.put("excessiveThreshold", excessiveThreshold);
        config.put("maximumDifference", maximumDifference);
        config.put("rewindMaximumDifference", rewindMaximumDifference);
        ctx.json(new StdResp(true, null, config));
    }

    @Override
    public boolean isThreadSafe() {
        return false;
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    @Override
    public void onDisable() {
        Main.getEventBus().unregister(this);
        Main.getReloadManager().unregister(this);
        try (prefixCache; addrCache) {
            // Close both caches even if one write fails.
        } catch (Exception e) {
            log.warn("Unable to close cache instance", e);
        }
    }


    private void reloadConfig() {
        this.banDuration = getConfig().getLong("ban-duration", 0);
        this.torrentMinimumSize = getConfig().getLong("minimum-size");
        this.blockExcessiveClients = getConfig().getBoolean("block-excessive-clients");
        this.excessiveThreshold = getConfig().getDouble("excessive-threshold");
        this.maximumDifference = getConfig().getDouble("maximum-difference");
        this.rewindMaximumDifference = getConfig().getDouble("rewind-maximum-difference");
        this.ipv4PrefixLength = getConfig().getInt("ipv4-prefix-length");
        this.ipv6PrefixLength = getConfig().getInt("ipv6-prefix-length");
        this.persistDuration = getConfig().getLong("persist-duration");
        this.maxWaitDuration = getConfig().getLong("max-wait-duration");
        this.fastPcbTestPercentage = getConfig().getDouble("fast-pcb-test-percentage");
        this.fastPcbTestBlockingDuration = getConfig().getLong("fast-pcb-test-block-duration");

        this.blockAbnormalColdStart = getConfig().getBoolean("block-abnormal-cold-start-client");
        this.blockAbnormalColdStartTorrentSizeLimit = getConfig().getLong("block-abnormal-cold-start-torrent-size-limit");
        this.blockAbnormalColdStartDetectionProgress = getConfig().getDouble("block-abnormal-cold-start-detection-progress");
        this.blockAbnormalColdStartDetectionSize = getConfig().getLong("block-abnormal-cold-start-detection-size");
        this.blockAbnormalColdStartMinimumProgress = getConfig().getDouble("block-abnormal-cold-start-minimum-progress");
        getCache().invalidateAll();
    }


    @Override
    public @NotNull CheckResult shouldBanPeer(@NotNull Torrent torrent, @NotNull Peer peer, @NotNull Downloader downloader, @NotNull PipelineTask<?> task) {
        StructuredData<String, Object> structuredData = StructuredData.create();
        if (isHandShaking(peer)) {
            return handshaking();
        }
        // 处理 IPV6
        IPAddress peerPrefix;
        IPAddress peerIp = peer.getPeerAddress().getAddress();
        structuredData.add("peerIp", peerIp.toCompressedString());
        if (peerIp.isIPv4()) {
            peerPrefix = peerIp.toPrefixBlock(ipv4PrefixLength);
        } else {
            peerPrefix = peerIp.toPrefixBlock(ipv6PrefixLength);
        }
        String peerPrefixString = peerPrefix.toString();
        structuredData.add("peerPrefix", peerPrefixString);
        var prefix = String.format("%s,%s,%s,%s,%s", downloader.getId(), torrent.getId(), peerPrefixString, peerIp.toInetAddress(), peer.getPeerAddress().getPort());
        structuredData.add("peerPrefixStr", prefix);
        if (torrent.getSize() <= 0) {
            return pass(structuredData);
        }
        String hwKey = downloader.getId() + ":" + torrent.getId();
        long highWaterCompletedSize = completedSizeHighWater.asMap().merge(hwKey, torrent.getCompletedSize(), Math::max);
        if (!isUploadingToPeer(peer)) {
            return pass(structuredData);
        }
        task.setComment(true, "Loading data from DB for: " + prefix);
        var rangeKey = new CacheKeyPrefix(downloader.getId(), torrent.getId(), peerPrefixString);
        var addrKey = new CacheKeyAddr(downloader.getId(), torrent.getId(), peerIp.toInetAddress());
        // Always acquire range before address. Both entries stay pinned throughout the check.
        return prefixCache.compute(rangeKey, () -> loadRange(rangeKey), range ->
                addrCache.compute(addrKey, () -> loadAddress(addrKey, peer.getPeerAddress().getPort()), address ->
                        checkProgress(torrent, peer, downloader, task, structuredData, prefix, highWaterCompletedSize, range, address)));
    }

    private CheckResult checkProgress(Torrent torrent, Peer peer, Downloader downloader, PipelineTask<?> task,
                                      StructuredData<String, Object> structuredData, String prefix,
                                      long highWaterCompletedSize, PCBRangeEntity rangeEntity, PCBAddressEntity addressEntity) {
        task.setComment(false, "Executing and determining whether to ban the peer based on loaded data and current report.");
        structuredData.add("rangeEntity", rangeEntity.toString());
        structuredData.add("addressEntity", addressEntity.toString());
        long computedUploadedIncremental; // 上传增量
        if (peer.getUploaded() < addressEntity.getLastReportUploaded()) {
            computedUploadedIncremental = peer.getUploaded();
        } else {
            computedUploadedIncremental = peer.getUploaded() - addressEntity.getLastReportUploaded();
        }
        // 累加 IP、IP段 上传增量
        structuredData.add("computedUploadedIncremental", computedUploadedIncremental);
        addressEntity.setTrackingUploadedIncreaseTotal(addressEntity.getTrackingUploadedIncreaseTotal() + computedUploadedIncremental);
        rangeEntity.setTrackingUploadedIncreaseTotal(rangeEntity.getTrackingUploadedIncreaseTotal() + computedUploadedIncremental);
        // 获取真实已上传量（下载器报告、IP增量总计，段增量总计，三者取最大）
        final long computedUploaded = Math.max(peer.getUploaded(), Math.max(addressEntity.getTrackingUploadedIncreaseTotal(), rangeEntity.getTrackingUploadedIncreaseTotal()));
        structuredData.add("computedUploaded", computedUploaded);
        try {
            final long torrentSize = torrent.getSize();
            structuredData.add("torrentSize", torrentSize);
            final long completedSize = Math.max(torrent.getCompletedSize(), highWaterCompletedSize);
            structuredData.add("completedSize", completedSize);
            final long computedCompletedSize = Math.max(completedSize, Math.max(rangeEntity.getLastTorrentCompletedSize(), addressEntity.getLastTorrentCompletedSize()));
            structuredData.add("computedCompletedSize", computedCompletedSize);
            // 过滤
            if (torrentSize <= 0) {
                return pass(structuredData);
            }
            if (!isUploadingToPeer(peer)) {
                return pass(structuredData);
            }
            structuredData
                    .add("torrentSize", torrentSize)
                    .add("completedSize", completedSize)
                    .add("computedCompletedSize", computedCompletedSize)
                    .add("peerReportUploaded", peer.getUploaded())
                    .add("peerLastReportUploaded", addressEntity.getLastReportUploaded())
                    .add("prefixLastReportUploaded", rangeEntity.getLastReportUploaded())
                    .add("peerTrackingUploadedIncreaseTotal", addressEntity.getTrackingUploadedIncreaseTotal())
                    .add("prefixTrackingUploadedIncreaseTotal", rangeEntity.getTrackingUploadedIncreaseTotal())
                    .add("actualUploaded", computedUploaded)
                    .add("uploadedIncremental", computedUploadedIncremental)
                    .add("fileTooSmall", fileTooSmall(torrentSize))
                    .add("fastPcbTestPercentage", fastPcbTestPercentage);
            // 快速 PCB 测试
            {
                task.setComment(false, "Run fastPcbTest for " + prefix);
                CheckResult result = fastPcbTest(addressEntity, rangeEntity, computedUploaded, torrentSize, structuredData, downloader);
                if (result != null) return result;
            }
            // 计算进度信息
            final double computedProgress = (double) computedUploaded / torrentSize; // 实际进度
            final double clientReportedProgress = peer.getProgress(); // 客户端汇报进度
            structuredData.add("computedProgress", computedProgress);
            structuredData.add("clientReportedProgress", clientReportedProgress);
            // 过量下载检查
            // actualUploaded = -1 代表客户端不支持统计此 Peer 总上传量
            {
                task.setComment(false, "Run excessiveClientTest for " + prefix);
                CheckResult result = excessiveClient(computedUploaded, torrentSize, structuredData, rangeEntity, addressEntity, completedSize, computedCompletedSize);
                if (result != null) return result;
            }
            // 如果客户端报告自己进度更多，则跳过检查
            if (computedProgress <= clientReportedProgress) {
                return pass(structuredData);
            }
            // 计算进度差异
            // isUploadingToPeer 是为了确认下载器再给对方上传数据，因为对方使用 “超级做种” 时汇报的进度可能并不准确
            {
                task.setComment(false, "Run differenceTest for " + prefix);
                CheckResult result = differenceTest(rangeEntity, addressEntity, clientReportedProgress, computedProgress, structuredData, torrentSize, peer);
                if (result != null) return result;
            }
            {
                task.setComment(false, "Run progressRewindTest for " + prefix);
                CheckResult result = progressRewind(peer, structuredData, rangeEntity, addressEntity, clientReportedProgress, computedProgress, torrentSize);
                if (result != null) return result;
            }
            // 检查异常冷启动
            {
                task.setComment(false, "Run abnormalColdStartTest for " + prefix);
                CheckResult result = abnormalColdStart(peer, structuredData, rangeEntity, addressEntity, clientReportedProgress, torrentSize);
                if (result != null) return result;
            }

            //return new CheckResult(getClass(), PeerAction.NO_ACTION, "N/A", String.format(Lang.MODULE_PCB_PEER_BAN_INCORRECT_PROGRESS, percent(clientProgress), percent(actualProgress), percent(difference)));
            return pass(structuredData);
        } finally {
            // 值未变化时 setter 不会标脏；仅在已脏时更新 lastTimeSeen
            addressEntity.setLastReportUploaded(peer.getUploaded());
            if (peer.getProgress() != 0.0d) { // 不要保存 0.0d 的，避免覆盖库中数据，导致触发 PCB 立刻封禁
                addressEntity.setLastReportProgress(peer.getProgress());
                rangeEntity.setLastReportProgress(peer.getProgress());
            }
            addressEntity.setLastTorrentCompletedSize(Math.max(highWaterCompletedSize, addressEntity.getLastTorrentCompletedSize()));
            if (addressEntity.isDirty()) {
                addressEntity.setLastTimeSeen(OffsetDateTime.now());
            }
            rangeEntity.setLastReportUploaded(peer.getUploaded());
            rangeEntity.setLastTorrentCompletedSize(Math.max(highWaterCompletedSize, rangeEntity.getLastTorrentCompletedSize()));
            if (rangeEntity.isDirty()) {
                rangeEntity.setLastTimeSeen(OffsetDateTime.now());
            }
        }
    }

    private @Nullable CheckResult abnormalColdStart(Peer peer, StructuredData<String, Object> structuredData, PCBRangeEntity rangeEntity,
                                                   PCBAddressEntity addressEntity, double clientReportedProgress, long torrentSize) {
        if (!blockAbnormalColdStart) {
            structuredData.add("blockAbnormalColdStartEndReason", "Cold start detection is disabled.");
            return null;
        }
        structuredData.add("blockAbnormalColdStartTorrentSizeLimit", blockAbnormalColdStartTorrentSizeLimit);
        if (fileTooSmall(torrentSize) || torrentSize < blockAbnormalColdStartTorrentSizeLimit) {
            structuredData.add("blockAbnormalColdStartEndReason", "Torrent too small");
            return null;
        }
        if (!isUploadingToPeer(peer)) {
            structuredData.add("blockAbnormalColdStartEndReason", "Not uploading to peer");
            return null;
        }
        structuredData.add("blockAbnormalColdStartDetectionProgress", blockAbnormalColdStartDetectionProgress);
        structuredData.add("blockAbnormalColdStartDetectionSize", blockAbnormalColdStartDetectionSize);
        structuredData.add("blockAbnormalColdStartMinimumProgress", blockAbnormalColdStartMinimumProgress);
        long calcDetectionSize = (long) Math.ceil(torrentSize * blockAbnormalColdStartDetectionProgress);
        long actualDetectionSize = Math.max(calcDetectionSize, blockAbnormalColdStartDetectionSize);
        structuredData.add("calcDetectionSize", calcDetectionSize);
        structuredData.add("actualDetectionSize", actualDetectionSize);
        long addressUploaded = Math.max(peer.getUploaded(), addressEntity.getTrackingUploadedIncreaseTotal());
        structuredData.add("coldStartAddressUploaded", addressUploaded);
        if (addressUploaded < actualDetectionSize) {
            structuredData.add("blockAbnormalColdStartEndReason", "Uploaded bytes are below the cold start threshold.");
            return null; // 还没有达到检测阈值
        }
        if (clientReportedProgress >= blockAbnormalColdStartMinimumProgress) {
            structuredData.add("blockAbnormalColdStartEndReason", "clientReportedProgress is larger than blockAbnormalColdStartMinimumProgress, Peer seems reporting valid cold start progress data.");
            return null; // 已经超过检测阈值，Peer 达到了汇报的要求
        }
        // 上传了足够量数据，但是没达到汇报要求
        if (!isBanDelayWindowScheduled(rangeEntity, addressEntity)) {
            scheduleBanDelayWindow(rangeEntity, addressEntity);
            structuredData.add("blockAbnormalColdStartEndReason", "Illegal peer, ban delay window is scheduled.");
            return null;
        }
        if (isBanDelayWindowExpired(rangeEntity, addressEntity)) {
            rangeEntity.setProgressDifferenceCounter(rangeEntity.getProgressDifferenceCounter() + 1);
            addressEntity.setProgressDifferenceCounter(addressEntity.getProgressDifferenceCounter() + 1);
            resetBanDelayWindow(rangeEntity, addressEntity);
            structuredData.add("blockAbnormalColdStartEndReason", "Abnormal cold start peer");
            return new CheckResult(getClass(), PeerAction.BAN, banDuration, new TranslationComponent(Lang.MODULE_PCB_RULE_PEER_ABNORMAL_COLD_START),
                    new TranslationComponent(Lang.MODULE_PCB_PEER_ABNORMAL_COLD_START,
                            percent(clientReportedProgress),
                            percent((double) addressUploaded / torrentSize),
                            actualDetectionSize,
                            percent(blockAbnormalColdStartMinimumProgress)),
                    structuredData.add("type", "abnormalColdStart"));
        }
        structuredData.add("blockAbnormalColdStartEndReason", "Illegal peer, ban delay window not expired yey.");
        return null;
    }

    private @Nullable CheckResult differenceTest(PCBRangeEntity rangeEntity, PCBAddressEntity addressEntity, double clientReportedProgress, double computedProgress, StructuredData<String, Object> structuredData, long torrentSize, Peer peer) {
        double difference = Math.abs(computedProgress - clientReportedProgress);
        structuredData.add("difference", difference);
        if (fileTooSmall(torrentSize)) {
            structuredData.add("differenceTestEndReason", "Torrent too small");
            return null;
        }
        if (!isUploadingToPeer(peer)) {
            structuredData.add("differenceTestEndReason", "Not uploading to this peer.");
            return null;
        }
        if (difference > maximumDifference) {
            if (!isBanDelayWindowScheduled(rangeEntity, addressEntity)) {
                structuredData.add("differenceTestEndReason", "Illegal peer, ban delay window is scheduled.");
                scheduleBanDelayWindow(rangeEntity, addressEntity);
                return null;
            }
            if (isBanDelayWindowExpired(rangeEntity, addressEntity)) {
                structuredData.add("differenceTestEndReason", "Abnormal difference");
                rangeEntity.setProgressDifferenceCounter(rangeEntity.getProgressDifferenceCounter() + 1);
                addressEntity.setProgressDifferenceCounter(addressEntity.getProgressDifferenceCounter() + 1);
                resetBanDelayWindow(rangeEntity, addressEntity);
                return new CheckResult(getClass(), PeerAction.BAN, banDuration, new TranslationComponent(Lang.PCB_RULE_REACHED_MAX_DIFFERENCE),
                        new TranslationComponent(Lang.MODULE_PCB_PEER_BAN_INCORRECT_PROGRESS,
                                percent(clientReportedProgress),
                                percent(computedProgress),
                                percent(difference)),
                        structuredData.add("type", "deSyncDifference"));
            }
            structuredData.add("differenceTestEndReason", "Illegal peer, ban delay window not expired yet.");
            return null;
        }
        structuredData.add("fastPcbTestEndReason", "Nothing wrong");
        return null;
    }


    private @Nullable CheckResult progressRewind(@NotNull Peer peer, @NotNull StructuredData<String, Object> structuredData, @NotNull PCBRangeEntity rangeEntity, @NotNull PCBAddressEntity addressEntity, double clientReportedProgress, double computedProgress, long torrentSize) {
        if (fileTooSmall(torrentSize)) {
            structuredData.add("progressRewindEndReason", "Torrent too small");
            return null;
        }

        if (!isUploadingToPeer(peer)) {
            structuredData.add("progressRewindEndReason", "Not uploading to this peer.");
            return null;
        }

        if (rewindMaximumDifference <= 0) {
            structuredData.add("progressRewindEndReason", "rewindMaximumDifference is not set, skip progress rewind check.");
            return null;
        }

        double lastReportProgress = Math.max(addressEntity.getLastReportProgress(), rangeEntity.getLastReportProgress());
        double rewinded = lastReportProgress - peer.getProgress();
        structuredData.add("peerLastReportProgress", addressEntity.getLastReportProgress());
        structuredData.add("rangeLastRecordProgress", rangeEntity.getLastReportProgress());
        structuredData.add("lastReportProgress", lastReportProgress);
        structuredData.add("rewinded", rewinded);
        structuredData.add("rewindMaximumDifference", rewindMaximumDifference);
        log.debug("Debug: Peer {} rewind check: lastReportProgress={}, currentProgress={}, rewind={}, rewindMaximumDifference={}",
                peer.getPeerAddress(),
                percent(lastReportProgress),
                percent(peer.getProgress()),
                percent(rewinded),
                percent(rewindMaximumDifference)
        );

        if (rewinded > rewindMaximumDifference) {
            if (peer.getProgress() > 0.0d || isBanDelayWindowExpired(rangeEntity, addressEntity)) { // 满足等待时间或者 Peer 进度大于 0% (Peer 已更新 BIT_FIELD)
                structuredData.add("progressRewindEndReason", "Abnormal rewind");
                addressEntity.setRewindCounter(addressEntity.getRewindCounter() + 1);
                rangeEntity.setRewindCounter(rangeEntity.getRewindCounter() + 1);
                resetBanDelayWindow(rangeEntity, addressEntity);
                return new CheckResult(getClass(), PeerAction.BAN, banDuration, new TranslationComponent(Lang.PCB_RULE_PROGRESS_REWIND),
                        new TranslationComponent(Lang.MODULE_PCB_PEER_BAN_REWIND,
                                percent(clientReportedProgress),
                                percent(computedProgress),
                                percent(lastReportProgress),
                                percent(rewinded),
                                percent(rewindMaximumDifference)), structuredData.add("type", "rewindProgress"));
            } else {
                if (!isBanDelayWindowScheduled(rangeEntity, addressEntity)) {
                    structuredData.add("progressRewindEndReason", "Illegal peer, ban delay window is scheduled.");
                    scheduleBanDelayWindow(rangeEntity, addressEntity);
                } else {
                    structuredData.add("progressRewindEndReason", "Illegal peer, ban delay window not expired yet.");
                }
            }
        }
        structuredData.add("fastPcbTestEndReason", "Nothing wrong");
        return null;
    }

    private @Nullable CheckResult excessiveClient(long computedUploaded, long torrentSize, StructuredData<String, Object> structuredData, PCBRangeEntity rangeEntity, PCBAddressEntity addressEntity, long completedSize, long computedCompletedSize) {
        if (computedUploaded == -1 || !blockExcessiveClients) {
            structuredData.add("excessiveClientEndReason", "computedUploaded is -1 or blockExcessiveClients is false, skip excessive client test.");
            return null;
        }
        boolean exceedsTorrentSize = computedUploaded > torrentSize;
        structuredData.add("exceedsTorrentSize", exceedsTorrentSize);
        if (!exceedsTorrentSize && (ExternalSwitch.parse("pbh.pcb.disable-completed-excessive") != null
                || completedSize <= 0 || computedUploaded <= completedSize)) {
            structuredData.add("excessiveClientEndReason", "Nothing wrong or computedUploaded is not exceed completedSize, skip excessive client test.");
            return null;
        }
        long referenceSize = exceedsTorrentSize ? torrentSize : computedCompletedSize;
        long maxAllowedExcessiveThreshold = (long) (Math.max(referenceSize, torrentMinimumSize) * excessiveThreshold);
        structuredData.add("referenceSize", referenceSize);
        structuredData.add("maxAllowedExcessiveThreshold", maxAllowedExcessiveThreshold);

        if (computedUploaded <= maxAllowedExcessiveThreshold) {
            structuredData.add("excessiveClientEndReason", exceedsTorrentSize
                    ? "Sus peer, but not exceed max allowed excessive threshold."
                    : "Sus peer, but not exceed max allowed excessive threshold for incomplete task.");
            return null;
        }
        structuredData.add("excessiveClientEndReason", "Abnormal excessive download");
        resetBanDelayWindow(rangeEntity, addressEntity);
        return new CheckResult(getClass(), PeerAction.BAN, banDuration,
                new TranslationComponent(Lang.PCB_RULE_REACHED_MAX_ALLOWED_EXCESSIVE_THRESHOLD),
                exceedsTorrentSize
                        ? new TranslationComponent(Lang.MODULE_PCB_EXCESSIVE_DOWNLOAD,
                        torrentSize, computedUploaded, maxAllowedExcessiveThreshold)
                        : new TranslationComponent(Lang.MODULE_PCB_EXCESSIVE_DOWNLOAD_INCOMPLETE,
                        torrentSize, completedSize, computedUploaded, maxAllowedExcessiveThreshold),
                structuredData.add("type", exceedsTorrentSize
                        ? "excessiveMaxDownloadThreshold"
                        : "excessiveMaxDownloadThresholdForIncompleteTask"));
    }

    private @Nullable CheckResult fastPcbTest(PCBAddressEntity addressEntity, PCBRangeEntity rangeEntity, long computedUploaded, long torrentSize, StructuredData<String, Object> structuredData, Downloader downloader) {
        if (!(fastPcbTestPercentage > 0)) {
            structuredData.add("fastPcbTestEndReason", "fastPcbTestPercentage is not set, skip fast pcb test.");
            return null;
        }
        if (fileTooSmall(torrentSize)) {
            structuredData.add("fastPcbTestEndReason", "Torrent too small");
            return null;
        }
        if (!downloader.getFeatureFlags().contains(DownloaderFeatureFlag.UNBAN_IP)) {
            structuredData.add("fastPcbTestEndReason", "Downloader does not support UNBAN_IP feature, skip fast pcb test.");
            return null;
        }
        // 只在 <= 0（也就是从未测试过）的情况下对其进行测试
        if (!addressEntity.getFastPcbTestExecuteAt().isEqual(TimeUtil.zeroOffsetDateTime)) {
            if (!rangeEntity.getFastPcbTestExecuteAt().isEqual(TimeUtil.zeroOffsetDateTime)) {
                structuredData.add("fastPcbTestEndReason", "Both address and range have been tested, skip fast pcb test.");
                return null;
            }
        }
        // 如果上传量大于设置的比率，我们主动断开一次连接，封禁 Peer 一段时间，并尽快解除封禁
        if (computedUploaded >= (fastPcbTestPercentage * torrentSize)) {
            addressEntity.setFastPcbTestExecuteAt(OffsetDateTime.now());
            rangeEntity.setFastPcbTestExecuteAt(OffsetDateTime.now());
            structuredData.add("fastPcbTestEndReason", "Peer uploaded more than fastPcbTestPercentage, ban for disconnect.");
            return new CheckResult(getClass(), PeerAction.BAN_FOR_DISCONNECT, fastPcbTestBlockingDuration,
                    new TranslationComponent(Lang.PCB_RULE_PEER_PROGRESS_CHEAT_TESTING),
                    new TranslationComponent(Lang.PCB_DESCRIPTION_PEER_PROGRESS_CHEAT_TESTING),
                    structuredData.add("type", "fastPcbTest")
            );
        }
        structuredData.add("fastPcbTestEndReason", "Nothing wrong");
        return null;
    }

    private void scheduleBanDelayWindow(@Nullable PCBRangeEntity rangeEntity, @Nullable PCBAddressEntity addressEntity) {
        if (rangeEntity != null && rangeEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() <= 0) {
            rangeEntity.setBanDelayWindowEndAt(OffsetDateTime.now().plus(this.maxWaitDuration, ChronoUnit.MILLIS));
        }
        if (addressEntity != null && addressEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() <= 0) {
            addressEntity.setBanDelayWindowEndAt(OffsetDateTime.now().plus(this.maxWaitDuration, ChronoUnit.MILLIS));
        }
    }

    private boolean isBanDelayWindowScheduled(@Nullable PCBRangeEntity rangeEntity, @Nullable PCBAddressEntity addressEntity) {
        return rangeEntity != null && rangeEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0
                || addressEntity != null && addressEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0;
    }

    private boolean isBanDelayWindowExpired(@Nullable PCBRangeEntity rangeEntity, @Nullable PCBAddressEntity addressEntity) {
        return (rangeEntity != null && rangeEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0
                && rangeEntity.getBanDelayWindowEndAt().isBefore(OffsetDateTime.now()))
                || (addressEntity != null && addressEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0
                && addressEntity.getBanDelayWindowEndAt().isBefore(OffsetDateTime.now()));
    }

    private void resetBanDelayWindow(@Nullable PCBRangeEntity rangeEntity, @Nullable PCBAddressEntity addressEntity) {
        if (rangeEntity != null && rangeEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0) {
            rangeEntity.setBanDelayWindowEndAt(TimeUtil.zeroOffsetDateTime);
        }
        if (addressEntity != null && addressEntity.getBanDelayWindowEndAt().toInstant().toEpochMilli() > 0) {
            addressEntity.setBanDelayWindowEndAt(TimeUtil.zeroOffsetDateTime);
        }
    }

    private boolean isUploadingToPeer(Peer peer) {
        return peer.getUploadSpeed() > 0 || peer.getUploaded() > 0;
    }

    private boolean fileTooSmall(long torrentSize) {
        return torrentSize < torrentMinimumSize;
    }

    @NotNull
    private PCBRangeEntity loadRange(CacheKeyPrefix key) {
        var entity = pcbRangeDao.fetchFromDatabase(key.torrentId(), key.peerAddressPrefix(), key.downloader());
        if (entity != null) return entity;
        var now = OffsetDateTime.now();
        entity = new PCBRangeEntity(null, key.peerAddressPrefix(), key.torrentId(), 0, 0, 0, 0, 0,
                now, now, key.downloader(), TimeUtil.zeroOffsetDateTime, TimeUtil.zeroOffsetDateTime, 0);
        entity.setDirty(true);
        return entity;
    }

    private PCBAddressEntity loadAddress(CacheKeyAddr key, int port) {
        var entity = pcbAddressDao.fetchFromDatabase(key.torrentId(), key.peerAddressIp(), port, key.downloader());
        if (entity != null) return entity;
        var now = OffsetDateTime.now();
        entity = new PCBAddressEntity(null, key.peerAddressIp(), port, key.torrentId(), 0, 0, 0, 0, 0,
                now, now, key.downloader(), TimeUtil.zeroOffsetDateTime, TimeUtil.zeroOffsetDateTime, 0);
        entity.setDirty(true);
        return entity;
    }

    private void batchFlushBackDatabasePrefix(List<PCBRangeEntity> values) {
        transactionTemplate.executeWithoutResult(_ -> values.forEach(pcbRangeDao::upsert));
    }

    private void batchFlushBackDatabaseAddr(List<PCBAddressEntity> values) {
        transactionTemplate.executeWithoutResult(_ -> values.forEach(pcbAddressDao::upsert));
    }

    private String percent(double d) {
        return MsgUtil.getPercentageFormatter().format(d);
    }

    public boolean isBlockAbnormalColdStart() {
        return blockAbnormalColdStart;
    }

    public long getBlockAbnormalColdStartTorrentSizeLimit() {
        return blockAbnormalColdStartTorrentSizeLimit;
    }

    public double getBlockAbnormalColdStartDetectionProgress() {
        return blockAbnormalColdStartDetectionProgress;
    }


    record CacheKeyPrefix(String downloader, String torrentId, String peerAddressPrefix) {
    }

    record CacheKeyAddr(String downloader, String torrentId, InetAddress peerAddressIp) {
    }

    private static final class HandleConfigResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "torrentMinimumSize",
                    ApiSchemas.type("integer"),
                    "blockExcessiveClients",
                    ApiSchemas.type("boolean"),
                    "excessiveThreshold",
                    ApiSchemas.type("number"),
                    "maximumDifference",
                    ApiSchemas.type("number"),
                    "rewindMaximumDifference",
                    ApiSchemas.type("number"));
        }
    }
}


