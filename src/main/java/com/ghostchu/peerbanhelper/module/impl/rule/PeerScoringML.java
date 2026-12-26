package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.ml.PeerFeatureExtractor;
import com.ghostchu.peerbanhelper.util.ml.PeerScoringModel;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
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

    @Autowired(required = false)
    private IPDBManager ipdbManager;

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

    private volatile @Nullable PeerScoringModel activeModel;
    private volatile long lastLoadedModelMtime = -1L;
    private volatile boolean missingModelWarned = false;

    private long banDuration;
    private String mode = MODE_SHADOW;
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
    public void onEnable() {
        reloadConfig();
        Main.getReloadManager().register(this);
    }

    @Override
    public void onDisable() {
        Main.getReloadManager().unregister(this);
        sessionCache.invalidateAll();
        ipTorrentsCache.invalidateAll();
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

    private synchronized void reloadModelIfNeeded(boolean force) {
        File file = resolveModelFile();
        if (!file.exists() || !file.isFile()) {
            if (!missingModelWarned) {
                log.warn(safeTlUI(Lang.MODULE_PEER_SCORING_ML_MODEL_MISSING, file.getAbsolutePath()));
                missingModelWarned = true;
            }
            if (force) {
                this.activeModel = null;
                this.lastLoadedModelMtime = -1L;
            }
            return;
        }
        long mtime = file.lastModified();
        if (!force && activeModel != null && mtime == lastLoadedModelMtime) {
            return;
        }
        try {
            PeerScoringModel loaded = PeerScoringModel.loadFromFile(file, expectedSha256);
            this.activeModel = loaded;
            this.lastLoadedModelMtime = mtime;
            this.missingModelWarned = false;
            log.info(safeTlUI(
                    Lang.MODULE_PEER_SCORING_ML_MODEL_LOADED,
                    loaded.getVersion(),
                    loaded.getNumTrees(),
                    String.format(Locale.ROOT, "%.4f", effectiveEnforceThreshold(loaded)),
                    mode
            ));
        } catch (IOException e) {
            log.error(safeTlUI(Lang.MODULE_PEER_SCORING_ML_MODEL_LOAD_FAILED, file.getAbsolutePath(), e.getMessage()), e);
        }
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
        float[] features = PeerFeatureExtractor.extract(
                torrent,
                peer,
                snapshot.totalUploaded,
                snapshot.totalDownloaded,
                Math.max(1L, durationSec),
                localTorrentsPerIp,
                localPortsPerIp,
                downloader.getType(),
                geoData,
                seedingProgressThreshold,
                model.getGeoRiskTables()
        );

        double score = model.predictProba(features);
        double enforceThr = effectiveEnforceThreshold(model);
        double shadowThr = effectiveShadowThreshold(model);

        structuredData
                .add("modelVersion", model.getVersion())
                .add("modelSha256", model.getSha256())
                .add("mode", mode)
                .add("score", score)
                .add("enforceThreshold", enforceThr)
                .add("shadowThreshold", shadowThr)
                .add("sessionDurationSec", durationSec)
                .add("localTorrentsPerIp", localTorrentsPerIp);

        if (score >= enforceThr) {
            List<PeerScoringModel.FeatureContribution> topReasons = model.explainTopFeatures(features, 3);
            String reasonsSummary = topReasons.stream()
                    .map(PeerScoringModel.FeatureContribution::featureName)
                    .collect(Collectors.joining(", "));
            structuredData.add("topReasons", reasonsSummary);

            if (MODE_ENFORCE.equals(mode)) {
                return new CheckResult(
                        getClass(),
                        PeerAction.BAN,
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
}
