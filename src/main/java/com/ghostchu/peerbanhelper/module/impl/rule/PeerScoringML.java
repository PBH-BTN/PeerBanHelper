package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.btn.BtnNetwork;
import com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilityPeerScoringModel;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.event.btn.BtnPeerScoringModelUpdateEvent;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.ModuleStatus;
import com.ghostchu.peerbanhelper.module.ModuleStatusType;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.ml.PeerFeatureExtractor;
import com.ghostchu.peerbanhelper.util.ml.PeerScoringModel;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.eventbus.Subscribe;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

/**
 * Local ML peer scoring CheckModule powered by Sparkle3-PeerML GBDT models.
 *
 * <p>Module name is intentionally {@code "PeerScoringML"} to match Sparkle3-PeerML's
 * {@code self_model_ban_modules} anti-self-poisoning exclusion list.
 */
@Slf4j
@Component
public final class PeerScoringML extends AbstractRuleFeatureModule implements Reloadable {

    private static final String MODE_ENFORCE = "enforce";
    private static final String MODE_SHADOW = "shadow";
    private static final String SOURCE_AUTO = "auto";
    private static final String SOURCE_BTN = "btn";
    private static final String SOURCE_LOCAL = "local";
    private static final String SOURCE_NONE = "none";
    private static final long STATS_TTL_MS = Duration.ofMinutes(15).toMillis();
    private static final int MAX_PEERS_PER_TORRENT_STATS = 2_000;
    private static final int MAX_TORRENTS_PER_IP_STATS = 500;

    @Autowired(required = false)
    private IPDBManager ipdbManager;
    @Autowired(required = false)
    private BtnNetwork btnNetwork;

    private final Cache<String, SessionSnapshot> sessionCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(30))
            .maximumSize(50_000)
            .build();

    private final Cache<String, Set<String>> ipTorrentsCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(15))
            .maximumSize(20_000)
            .build();

    private final Cache<String, Set<Integer>> ipPortsCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(15))
            .maximumSize(20_000)
            .build();

    private final Cache<String, ConcurrentHashMap<String, PeerTorrentStats>> torrentPeerStatsCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(15))
            .maximumSize(10_000)
            .build();

    private final Cache<String, ConcurrentHashMap<String, IpTorrentStats>> ipPeerStatsCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(15))
            .maximumSize(20_000)
            .build();

    private volatile @Nullable PeerScoringModel activeModel;
    private volatile String activeModelSource = SOURCE_NONE;
    private volatile long lastLoadedModelMtime = -1L;
    private volatile boolean missingModelWarned = false;

    private long banDuration;
    private String mode = MODE_SHADOW;
    private String modelSource = SOURCE_AUTO;
    private String modelPath = "ml/peer-scoring-model.json.gz";
    private String expectedSha256 = "";
    private boolean skipPrivateTorrents = true;
    private long minTrafficBytes = 1_048_576L;
    private long minObservationSeconds = 30L;
    private long zeroProgressGraceBytes = 16_777_216L;
    private double zeroProgressGraceRatio = 0.01;
    private double overrideShadowThreshold = -1.0;
    private double overrideEnforceThreshold = -1.0;
    private double seedingProgressThreshold = 0.999;

    @Override
    public @NotNull String getName() {
        return "PeerScoringML";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-scoring-ml";
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public boolean isThreadSafe() {
        return true;
    }

    @Override
    public @NotNull ModuleStatus getModuleStatus() {
        if (!isRegister()) {
            return ModuleStatus.builder()
                    .type(ModuleStatusType.DISABLED)
                    .description(new TranslationComponent(Lang.MODULE_STATUS_DESCRIPTION_DISABLED))
                    .build();
        }
        PeerScoringModel model = this.activeModel;
        if (model == null) {
            return ModuleStatus.builder()
                    .type(ModuleStatusType.ENABLED)
                    .description(new TranslationComponent(Lang.MODULE_PEER_SCORING_ML_STATUS_NO_MODEL, modelSource, mode))
                    .build();
        }
        return ModuleStatus.builder()
                .type(ModuleStatusType.ENABLED)
                .description(new TranslationComponent(
                        Lang.MODULE_PEER_SCORING_ML_STATUS_ACTIVE,
                        model.getVersion(),
                        activeModelSource,
                        model.getNumTrees(),
                        mode
                ))
                .build();
    }

    @Override
    public void onEnable() {
        reloadConfig();
        Main.getReloadManager().register(this);
        Main.getEventBus().register(this);
    }

    @Override
    public void onDisable() {
        Main.getReloadManager().unregister(this);
        Main.getEventBus().unregister(this);
        sessionCache.invalidateAll();
        ipTorrentsCache.invalidateAll();
        ipPortsCache.invalidateAll();
        torrentPeerStatsCache.invalidateAll();
        ipPeerStatsCache.invalidateAll();
    }

    @Subscribe
    public void onBtnModelUpdated(BtnPeerScoringModelUpdateEvent event) {
        if (!isRegister()) {
            return;
        }
        reloadModelIfNeeded(true);
        getCache().invalidateAll();
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    public void reloadConfig() {
        this.banDuration = getConfig().getLong("ban-duration", 0L);
        String rawMode = getConfig().getString("mode", MODE_SHADOW);
        this.mode = MODE_ENFORCE.equalsIgnoreCase(rawMode) ? MODE_ENFORCE : MODE_SHADOW;
        String rawSource = getConfig().getString("model-source", SOURCE_AUTO);
        if (SOURCE_BTN.equalsIgnoreCase(rawSource)) {
            this.modelSource = SOURCE_BTN;
        } else if (SOURCE_LOCAL.equalsIgnoreCase(rawSource)) {
            this.modelSource = SOURCE_LOCAL;
        } else {
            this.modelSource = SOURCE_AUTO;
        }
        this.modelPath = getConfig().getString("model-path", "ml/peer-scoring-model.json.gz");
        this.expectedSha256 = getConfig().getString("expected-sha256", "");
        this.skipPrivateTorrents = getConfig().getBoolean("skip-private-torrents", true);
        this.minTrafficBytes = Math.max(0L, getConfig().getLong("min-traffic-bytes", 1_048_576L));
        this.minObservationSeconds = Math.max(0L, getConfig().getLong("min-observation-seconds", 30L));
        this.zeroProgressGraceBytes = Math.max(0L, getConfig().getLong("zero-progress-grace-bytes", 16_777_216L));
        this.zeroProgressGraceRatio = Math.max(0.0, getConfig().getDouble("zero-progress-grace-ratio", 0.01));
        this.overrideShadowThreshold = getConfig().getDouble("shadow-threshold", -1.0);
        this.overrideEnforceThreshold = getConfig().getDouble("enforce-threshold", -1.0);
        this.seedingProgressThreshold = getConfig().getDouble("seeding-progress-threshold", 0.999);
        this.missingModelWarned = false;
        reloadModelIfNeeded(true);
    }

    /**
     * Package-private hook for unit testing and programmatic model injection.
     */
    public void setActiveModelForTesting(@Nullable PeerScoringModel model) {
        this.activeModel = model;
        this.activeModelSource = model == null ? SOURCE_NONE : SOURCE_LOCAL;
    }

    public void configureModelSourceForTesting(@NotNull String source, @NotNull String modelPath, @NotNull String expectedSha256, @Nullable BtnNetwork btnNetwork) {
        if (SOURCE_BTN.equalsIgnoreCase(source)) {
            this.modelSource = SOURCE_BTN;
        } else if (SOURCE_LOCAL.equalsIgnoreCase(source)) {
            this.modelSource = SOURCE_LOCAL;
        } else {
            this.modelSource = SOURCE_AUTO;
        }
        this.modelPath = modelPath;
        this.expectedSha256 = expectedSha256;
        this.btnNetwork = btnNetwork;
        this.missingModelWarned = false;
        reloadModelIfNeeded(true);
    }

    public @Nullable PeerScoringModel getActiveModel() {
        return this.activeModel;
    }

    public @NotNull String getActiveModelSource() {
        return this.activeModelSource;
    }

    public void configureForTesting(
            @NotNull String mode,
            long banDuration,
            boolean skipPrivateTorrents,
            long minTrafficBytes,
            long minObservationSeconds,
            double overrideShadowThreshold,
            double overrideEnforceThreshold,
            @Nullable IPDBManager ipdbManager
    ) {
        this.mode = MODE_ENFORCE.equalsIgnoreCase(mode) ? MODE_ENFORCE : MODE_SHADOW;
        this.banDuration = banDuration;
        this.skipPrivateTorrents = skipPrivateTorrents;
        this.minTrafficBytes = minTrafficBytes;
        this.minObservationSeconds = minObservationSeconds;
        this.overrideShadowThreshold = overrideShadowThreshold;
        this.overrideEnforceThreshold = overrideEnforceThreshold;
        this.ipdbManager = ipdbManager;
    }

    private File resolveModelFile() {
        File candidate = new File(modelPath);
        if (candidate.isAbsolute()) {
            return candidate;
        }
        return new File(Main.getDataDirectory(), modelPath);
    }

    private @Nullable PeerScoringModel resolveBtnModel() {
        if (btnNetwork == null) {
            return null;
        }
        var ability = btnNetwork.getAbilities().get(BtnAbilityPeerScoringModel.class);
        if (ability instanceof BtnAbilityPeerScoringModel mlAbility) {
            return mlAbility.getActiveModel();
        }
        return null;
    }

    private synchronized void reloadModelIfNeeded(boolean force) {
        if (SOURCE_LOCAL.equals(modelSource)) {
            loadLocalModel(force, true);
            return;
        }
        if (SOURCE_BTN.equals(modelSource)) {
            applyBtnModel(force);
            return;
        }
        // auto: local file overrides BTN when present, otherwise fall back to BTN
        File file = resolveModelFile();
        if (file.exists() && file.isFile()) {
            loadLocalModel(force, false);
            return;
        }
        if (!applyBtnModel(force)) {
            if (!missingModelWarned) {
                log.warn(safeTlUI(Lang.MODULE_PEER_SCORING_ML_MODEL_MISSING, file.getAbsolutePath()));
                missingModelWarned = true;
            }
        }
    }

    private void loadLocalModel(boolean force, boolean warnIfMissing) {
        File file = resolveModelFile();
        if (!file.exists() || !file.isFile()) {
            if (warnIfMissing && !missingModelWarned) {
                log.warn(safeTlUI(Lang.MODULE_PEER_SCORING_ML_MODEL_MISSING, file.getAbsolutePath()));
                missingModelWarned = true;
            }
            if (force) {
                this.activeModel = null;
                this.activeModelSource = SOURCE_NONE;
                this.lastLoadedModelMtime = -1L;
            }
            return;
        }
        long mtime = file.lastModified();
        if (!force && activeModel != null && SOURCE_LOCAL.equals(activeModelSource) && mtime == lastLoadedModelMtime) {
            return;
        }
        try {
            PeerScoringModel loaded = PeerScoringModel.loadFromFile(file, expectedSha256);
            this.activeModel = loaded;
            this.activeModelSource = SOURCE_LOCAL;
            this.lastLoadedModelMtime = mtime;
            this.missingModelWarned = false;
            log.info(safeTlUI(
                    Lang.MODULE_PEER_SCORING_ML_MODEL_LOADED,
                    loaded.getVersion(),
                    loaded.getNumTrees(),
                    String.format(Locale.ROOT, "%.4f", effectiveEnforceThreshold(loaded)),
                    mode + " (" + SOURCE_LOCAL + ")"
            ));
            if (!loaded.getMissingFeatures().isEmpty()) {
                log.warn("[PeerScoringML] Model {} expects {} feature(s) not provided by current extractor (defaulting to NaN): {}",
                        loaded.getVersion(), loaded.getMissingFeatures().size(), loaded.getMissingFeatures());
            }
        } catch (IOException e) {
            log.error(safeTlUI(Lang.MODULE_PEER_SCORING_ML_MODEL_LOAD_FAILED, file.getAbsolutePath(), e.getMessage()), e);
        }
    }

    private boolean applyBtnModel(boolean force) {
        PeerScoringModel btnModel = resolveBtnModel();
        if (btnModel == null) {
            if (force) {
                this.activeModel = null;
                this.activeModelSource = SOURCE_NONE;
                this.lastLoadedModelMtime = -1L;
            }
            return false;
        }
        if (expectedSha256 != null && !expectedSha256.isBlank()
                && !expectedSha256.trim().equalsIgnoreCase(btnModel.getSha256())) {
            log.error(safeTlUI(
                    Lang.MODULE_PEER_SCORING_ML_MODEL_LOAD_FAILED,
                    "BTN:" + btnModel.getVersion(),
                    "Model SHA-256 mismatch: expected=" + expectedSha256.trim() + ", actual=" + btnModel.getSha256()
            ));
            return false;
        }
        this.activeModel = btnModel;
        this.activeModelSource = SOURCE_BTN;
        this.lastLoadedModelMtime = -1L;
        this.missingModelWarned = false;
        log.info(safeTlUI(
                Lang.MODULE_PEER_SCORING_ML_MODEL_LOADED,
                btnModel.getVersion(),
                btnModel.getNumTrees(),
                String.format(Locale.ROOT, "%.4f", effectiveEnforceThreshold(btnModel)),
                mode + " (" + SOURCE_BTN + ")"
        ));
        if (!btnModel.getMissingFeatures().isEmpty()) {
            log.warn("[PeerScoringML] BTN model {} expects {} feature(s) not provided by current extractor (defaulting to NaN): {}",
                    btnModel.getVersion(), btnModel.getMissingFeatures().size(), btnModel.getMissingFeatures());
        }
        return true;
    }

    private double effectiveShadowThreshold(PeerScoringModel model) {
        return overrideShadowThreshold >= 0.0 ? overrideShadowThreshold : model.getShadowThreshold();
    }

    private double effectiveEnforceThreshold(PeerScoringModel model) {
        return overrideEnforceThreshold >= 0.0 ? overrideEnforceThreshold : model.getEnforceThreshold();
    }

    @Override
    public @NotNull CheckResult shouldBanPeer(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            @NotNull Downloader downloader,
            @NotNull PipelineTask<?> task
    ) {
        StructuredData<String, Object> structuredData = StructuredData.create();
        PeerScoringModel model = this.activeModel;
        if (model == null) {
            structuredData.add("status", "model_not_loaded");
            return pass(structuredData);
        }
        if (isHandShaking(peer)) {
            return handshaking();
        }
        if (skipPrivateTorrents && torrent.isPrivate()) {
            structuredData.add("status", "skip_private_torrent");
            return pass(structuredData);
        }

        long nowMs = System.currentTimeMillis();
        String ip = peer.getPeerAddress().getIp();
        int port = peer.getPeerAddress().getPort();
        String downloaderId = downloader.getId();
        String torrentHash = torrent.getHash();

        // Update lightweight session tracker matching TrackedSwarmServiceImpl cumulative + offset semantics
        String sessionKey = downloaderId + "|" + torrentHash + "|" + ip + ":" + port;
        SessionSnapshot snapshot = updateSession(sessionKey, peer, nowMs);

        // Update local concurrent torrents count per IP within this downloader
        String ipKey = downloaderId + "|" + ip;
        Set<String> activeTorrents = ipTorrentsCache.getIfPresent(ipKey);
        if (activeTorrents == null) {
            activeTorrents = ConcurrentHashMap.newKeySet();
            ipTorrentsCache.put(ipKey, activeTorrents);
        }
        activeTorrents.add(torrentHash);
        int localTorrentsPerIp = activeTorrents.size();

        Set<Integer> activePorts = ipPortsCache.getIfPresent(ipKey);
        if (activePorts == null) {
            activePorts = ConcurrentHashMap.newKeySet();
            ipPortsCache.put(ipKey, activePorts);
        }
        activePorts.add(port);
        int localPortsPerIp = activePorts.size();

        long durationSec = Math.max(0L, (nowMs - snapshot.firstSeenMs) / 1000L);
        long safeDurationSec = Math.max(1L, durationSec);
        double uploadRateKbps = (snapshot.totalUploaded / 1024.0) / safeDurationSec;
        double peerProgress = clamp(peer.getProgress(), 0.0, 1.0);
        String subnetKey = computeSubnetKey(peer);
        String peerIdNorm = PeerFeatureExtractor.normalizeIdentity(safePeerId(peer));
        String clientNameNorm = PeerFeatureExtractor.normalizeIdentity(peer.getClientName());
        String identityKey = peerIdNorm + "|" + clientNameNorm;
        boolean zeroProgHighTraffic = peerProgress <= 0.001 && snapshot.totalUploaded >= zeroProgressGraceBytes;

        PeerFeatureExtractor.LocalContext localContext = updateAndBuildLocalContext(
                downloaderId + "|" + torrentHash,
                ipKey,
                ip + ":" + port,
                torrentHash,
                subnetKey,
                snapshot.totalUploaded,
                snapshot.totalDownloaded,
                uploadRateKbps,
                peerProgress,
                identityKey,
                zeroProgHighTraffic,
                nowMs
        );

        if (snapshot.totalUploaded < minTrafficBytes && snapshot.totalDownloaded < minTrafficBytes) {
            structuredData.add("status", "below_min_traffic");
            return pass(structuredData);
        }
        if (durationSec < minObservationSeconds) {
            structuredData.add("status", "below_min_observation");
            return pass(structuredData);
        }
        // Protect legitimate newly-joined peers downloading their first piece (0% reported progress)
        if (peer.getProgress() <= 0.001) {
            boolean metBytes = snapshot.totalUploaded >= zeroProgressGraceBytes;
            boolean metRatio = torrent.getSize() > 0
                    && ((double) snapshot.totalUploaded / torrent.getSize()) >= zeroProgressGraceRatio;
            if (!metBytes && !metRatio) {
                structuredData.add("status", "zero_progress_grace");
                return pass(structuredData);
            }
        }

        IPGeoData geoData = lookupGeoIp(peer);
        float[] rawFeatures = PeerFeatureExtractor.extract(
                torrent,
                peer,
                snapshot.totalUploaded,
                snapshot.totalDownloaded,
                safeDurationSec,
                localTorrentsPerIp,
                localPortsPerIp,
                downloader.getType(),
                geoData,
                seedingProgressThreshold,
                model.getGeoRiskTables(),
                localContext
        );
        float[] features = model.alignFromExtractor(rawFeatures);

        double score = model.predictProba(features);
        double enforceThr = effectiveEnforceThreshold(model);
        double shadowThr = effectiveShadowThreshold(model);

        structuredData
                .add("modelVersion", model.getVersion())
                .add("modelSource", activeModelSource)
                .add("modelSha256", model.getSha256())
                .add("mode", mode)
                .add("score", score)
                .add("enforceThreshold", enforceThr)
                .add("shadowThreshold", shadowThr)
                .add("sessionDurationSec", durationSec)
                .add("localTorrentsPerIp", localTorrentsPerIp)
                .add("localSubnetPeersPerTorrent", localContext.localSubnetPeersPerTorrent());

        if (score >= enforceThr) {
            List<PeerScoringModel.FeatureContribution> topReasons = model.explainTopFeatures(features, 3);
            String reasonsSummary = topReasons.stream()
                    .map(PeerScoringModel.FeatureContribution::featureName)
                    .collect(Collectors.joining(", "));
            structuredData.add("topReasons", reasonsSummary);

            if (MODE_ENFORCE.equals(mode)) {
                return new CheckResult(
                        getClass(),
                        PeerAction.BAN_PERMISSIVE,
                        banDuration,
                        new TranslationComponent(Lang.MODULE_PEER_SCORING_ML_TITLE),
                        new TranslationComponent(
                                Lang.MODULE_PEER_SCORING_ML_BAN_DESCRIPTION,
                                String.format(Locale.ROOT, "%.4f", score),
                                String.format(Locale.ROOT, "%.4f", enforceThr),
                                reasonsSummary.isEmpty() ? "N/A" : reasonsSummary
                        ),
                        structuredData
                );
            } else {
                log.info(safeTlUI(
                        Lang.MODULE_PEER_SCORING_ML_SHADOW_HIT,
                        ip + ":" + port,
                        String.format(Locale.ROOT, "%.4f", score),
                        String.format(Locale.ROOT, "%.4f", enforceThr),
                        reasonsSummary.isEmpty() ? "N/A" : reasonsSummary
                ));
                structuredData.add("shadowWouldBan", true);
                return pass(structuredData);
            }
        }

        if (score >= shadowThr) {
            structuredData.add("suspiciousWatch", true);
        }
        return pass(structuredData);
    }

    private SessionSnapshot updateSession(String key, Peer peer, long nowMs) {
        long curUp = Math.max(0L, peer.getUploaded());
        long curDown = Math.max(0L, peer.getDownloaded());
        SessionSnapshot existing = sessionCache.getIfPresent(key);
        if (existing == null) {
            SessionSnapshot created = new SessionSnapshot(nowMs, curUp, curDown, curUp, curDown);
            sessionCache.put(key, created);
            return created;
        }
        synchronized (existing) {
            long deltaUp = curUp >= existing.lastUpOffset ? (curUp - existing.lastUpOffset) : curUp;
            long deltaDown = curDown >= existing.lastDownOffset ? (curDown - existing.lastDownOffset) : curDown;
            existing.totalUploaded += deltaUp;
            existing.totalDownloaded += deltaDown;
            existing.lastUpOffset = curUp;
            existing.lastDownOffset = curDown;
            return existing;
        }
    }

    private @Nullable IPGeoData lookupGeoIp(@NotNull Peer peer) {
        if (ipdbManager == null) {
            return null;
        }
        try {
            InetAddress inet = peer.getPeerAddress().getAddress().toInetAddress();
            IPDBManager.IPDBResponse resp = ipdbManager.queryIPDB(inet);
            if (resp != null && resp.geoData() != null) {
                return resp.geoData().get();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String safeTlUI(Lang key, Object... args) {
        try {
            return tlUI(key, args);
        } catch (Throwable ignored) {
            return key.name() + " " + java.util.Arrays.toString(args);
        }
    }

    private PeerFeatureExtractor.LocalContext updateAndBuildLocalContext(
            String torrentKey,
            String ipKey,
            String peerEndpointKey,
            String torrentHash,
            String subnetKey,
            long toPeerBytes,
            long fromPeerBytes,
            double uploadRateKbps,
            double peerProgress,
            String identityKey,
            boolean zeroProgHighTraffic,
            long nowMs
    ) {
        long expireBefore = nowMs - STATS_TTL_MS;

        ConcurrentHashMap<String, PeerTorrentStats> torrentMap = torrentPeerStatsCache.getIfPresent(torrentKey);
        if (torrentMap == null) {
            torrentMap = new ConcurrentHashMap<>();
            torrentPeerStatsCache.put(torrentKey, torrentMap);
        }
        torrentMap.put(peerEndpointKey, new PeerTorrentStats(subnetKey, toPeerBytes, uploadRateKbps, peerProgress, nowMs));
        if (torrentMap.size() > MAX_PEERS_PER_TORRENT_STATS) {
            torrentMap.entrySet().removeIf(e -> e.getValue().lastUpdatedMs < expireBefore);
        }

        int size = torrentMap.size();
        double[] toVals = new double[size];
        double[] rateVals = new double[size];
        double[] progVals = new double[size];
        int count = 0;
        int subnetPeers = 0;
        for (PeerTorrentStats st : torrentMap.values()) {
            if (st.lastUpdatedMs < expireBefore) {
                continue;
            }
            if (count < size) {
                toVals[count] = st.toPeerBytes;
                rateVals[count] = st.uploadRateKbps;
                progVals[count] = st.progress;
                count++;
            }
            if (subnetKey.equals(st.subnetKey)) {
                subnetPeers++;
            }
        }
        double medianTo = median(toVals, count, Math.max(1_048_576.0, (double) toPeerBytes));
        double medianRate = median(rateVals, count, Math.max(1.0, uploadRateKbps));
        double medianProg = median(progVals, count, peerProgress);

        ConcurrentHashMap<String, IpTorrentStats> ipMap = ipPeerStatsCache.getIfPresent(ipKey);
        if (ipMap == null) {
            ipMap = new ConcurrentHashMap<>();
            ipPeerStatsCache.put(ipKey, ipMap);
        }
        ipMap.put(torrentHash, new IpTorrentStats(toPeerBytes, fromPeerBytes, identityKey, zeroProgHighTraffic, nowMs));
        if (ipMap.size() > MAX_TORRENTS_PER_IP_STATS) {
            ipMap.entrySet().removeIf(e -> e.getValue().lastUpdatedMs < expireBefore);
        }

        double totalTo = 0.0;
        double totalFrom = 0.0;
        Set<String> distinctIdentities = new HashSet<>();
        int zeroProgTorrents = 0;
        for (IpTorrentStats st : ipMap.values()) {
            if (st.lastUpdatedMs < expireBefore) {
                continue;
            }
            totalTo += Math.max(0.0, (double) st.toPeerBytes);
            totalFrom += Math.max(0.0, (double) st.fromPeerBytes);
            distinctIdentities.add(st.identityKey);
            if (st.zeroProgressHighTraffic) {
                zeroProgTorrents++;
            }
        }
        double totalShareRatio = totalFrom / (totalTo + 1024.0);

        return new PeerFeatureExtractor.LocalContext(
                Math.max(1, subnetPeers),
                medianTo,
                medianRate,
                medianProg,
                totalShareRatio,
                Math.max(1, distinctIdentities.size()),
                zeroProgTorrents
        );
    }

    private static double median(double[] values, int count, double fallback) {
        if (count <= 0) {
            return fallback;
        }
        if (count == 1) {
            return values[0];
        }
        double[] copy = Arrays.copyOf(values, count);
        Arrays.sort(copy);
        int mid = count / 2;
        if ((count & 1) == 1) {
            return copy[mid];
        }
        return (copy[mid - 1] + copy[mid]) / 2.0;
    }

    private static String computeSubnetKey(Peer peer) {
        String ip = peer.getPeerAddress().getIp();
        if (ip == null || ip.isBlank()) {
            return "";
        }
        try {
            IPAddress addr = new IPAddressString(ip).getAddress();
            if (addr == null) {
                return ip;
            }
            if (addr.isIPv4Convertible()) {
                addr = addr.toIPv4();
            }
            int prefix = addr.isIPv6() ? 56 : 24;
            return addr.toPrefixBlock(prefix).toCanonicalString();
        } catch (Throwable ignored) {
            return ip;
        }
    }

    private static String safePeerId(Peer peer) {
        try {
            String pid = peer.getPeerId();
            return pid == null ? "" : pid;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static double clamp(double v, double min, double max) {
        if (Double.isNaN(v)) {
            return min;
        }
        return Math.max(min, Math.min(max, v));
    }

    private static final class SessionSnapshot {
        final long firstSeenMs;
        long totalUploaded;
        long totalDownloaded;
        long lastUpOffset;
        long lastDownOffset;

        SessionSnapshot(long firstSeenMs, long totalUploaded, long totalDownloaded, long lastUpOffset, long lastDownOffset) {
            this.firstSeenMs = firstSeenMs;
            this.totalUploaded = totalUploaded;
            this.totalDownloaded = totalDownloaded;
            this.lastUpOffset = lastUpOffset;
            this.lastDownOffset = lastDownOffset;
        }
    }

    private record PeerTorrentStats(
            String subnetKey,
            long toPeerBytes,
            double uploadRateKbps,
            double progress,
            long lastUpdatedMs
    ) {
    }

    private record IpTorrentStats(
            long toPeerBytes,
            long fromPeerBytes,
            String identityKey,
            boolean zeroProgressHighTraffic,
            long lastUpdatedMs
    ) {
    }
}
