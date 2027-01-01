package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.TorrentWrapper;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Slf4j
@Component
public class PeerSessionTracker extends AbstractFeatureModule implements BatchMonitorFeatureModule {

    private final AtomicBoolean peerRecordingEnabled = new AtomicBoolean(false);
    private final AtomicBoolean sessionAnalyseEnabled = new AtomicBoolean(false);

    private final Cache<SessionKey, TrackedPeerSession> sessionCache = CacheBuilder.newBuilder()
            .maximumSize(ExternalSwitch.parseInt("pbh.module.peer-session-tracker.cache-size", 10_000))
            .expireAfterAccess(Duration.ofMinutes(ExternalSwitch.parseLong("pbh.module.peer-session-tracker.expire-minutes", 30)))
            .build();

    private final ConcurrentHashMap<SessionDayKey, String> dailySessionFlags = new ConcurrentHashMap<>();

    public void setPeerRecordingEnabled(boolean enabled) {
        peerRecordingEnabled.set(enabled);
    }

    public void setSessionAnalyseEnabled(boolean enabled) {
        sessionAnalyseEnabled.set(enabled);
    }

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "Peer Session Tracker";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-session-tracker";
    }

    @Override
    public void onEnable() {
        // Controlled by downstream monitor modules
    }

    @Override
    public void onDisable() {
        sessionCache.invalidateAll();
        dailySessionFlags.clear();
    }

    @Override
    public void onPeersRetrieved(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull List<? extends Peer> peers, @NotNull PipelineTask<?> task) {
        boolean recordingOn = peerRecordingEnabled.get();
        boolean analyseOn = sessionAnalyseEnabled.get();
        if (!recordingOn && !analyseOn) {
            return;
        }
        task.setComment(true, "Update unified in-memory PeerSessionTracker");

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime startOfToday = TimeUtil.getStartOfToday(System.currentTimeMillis());
        String downloaderId = downloader.getId();
        String infoHash = torrent.getHash();

        for (Peer peer : peers) {
            boolean handshaking = peer.isHandshaking();
            String clientName = peer.getClientName();
            String peerId = peer.getPeerId();
            boolean recordable = (clientName != null && !clientName.isBlank())
                    || (peerId != null && !peerId.isBlank())
                    || !handshaking;
            if (handshaking && !recordable) {
                continue;
            }

            String ipStr = peer.getPeerAddress().getAddress().toCompressedString();
            int port = peer.getPeerAddress().getPort();

            if (recordingOn && recordable) {
                SessionKey key = new SessionKey(downloaderId, infoHash, ipStr, port);
                TrackedPeerSession session = sessionCache.getIfPresent(key);
                if (session == null) {
                    TrackedPeerSession created = new TrackedPeerSession(downloaderId, infoHash, ipStr, port, now);
                    TrackedPeerSession existing = sessionCache.asMap().putIfAbsent(key, created);
                    session = existing != null ? existing : created;
                }
                synchronized (session) {
                    updateRecordingFields(session, torrent, peer, now);
                }
            }

            if (analyseOn && !handshaking) {
                String flagsStr = peer.getFlags() == null || peer.getFlags().getLtStdString() == null
                        ? ""
                        : peer.getFlags().getLtStdString();
                dailySessionFlags.put(new SessionDayKey(startOfToday, downloaderId, infoHash, ipStr, port), flagsStr);
            }
        }
    }

    private void updateRecordingFields(TrackedPeerSession session, Torrent torrent, Peer peer, OffsetDateTime now) {
        TorrentWrapper torrentWrapper = new TorrentWrapper(torrent);
        PeerWrapper peerWrapper = new PeerWrapper(peer);
        boolean torrentChanged = session.latestTorrentWrapper == null
                || !Objects.equals(session.latestTorrentWrapper.getName(), torrentWrapper.getName())
                || session.latestTorrentWrapper.getSize() != torrentWrapper.getSize()
                || session.latestTorrentWrapper.isPrivateTorrent() != torrentWrapper.isPrivateTorrent();
        boolean peerChanged = session.latestPeerWrapper == null
                || !Objects.equals(session.latestPeerWrapper, peerWrapper);
        if (torrentChanged || peerChanged) {
            session.recordingTimestamp = now;
            session.latestTorrentWrapper = torrentWrapper;
            session.latestPeerWrapper = peerWrapper;
            session.recordingDirty = true;
        }
    }

    public void flushDirtyPeerRecords(@NotNull Consumer<List<PeerRecordServiceImpl.PeerRecordCachingEntire>> writer) {
        List<TrackedPeerSession> collected = new ArrayList<>();
        Map<RecordingFoldKey, PeerRecordServiceImpl.PeerRecordCachingEntire> folded = new LinkedHashMap<>();
        for (TrackedPeerSession session : sessionCache.asMap().values()) {
            synchronized (session) {
                if (session.recordingDirty && session.latestTorrentWrapper != null && session.latestPeerWrapper != null) {
                    session.recordingDirty = false;
                    collected.add(session);
                    RecordingFoldKey foldKey = new RecordingFoldKey(session.downloaderId, session.infoHash, session.ipStr);
                    PeerRecordServiceImpl.PeerRecordCachingEntire candidate = new PeerRecordServiceImpl.PeerRecordCachingEntire(
                            session.recordingTimestamp,
                            session.downloaderId,
                            session.latestTorrentWrapper,
                            session.latestPeerWrapper,
                            true
                    );
                    PeerRecordServiceImpl.PeerRecordCachingEntire existing = folded.get(foldKey);
                    if (existing == null || !candidate.getTimestamp().isBefore(existing.getTimestamp())) {
                        folded.put(foldKey, candidate);
                    }
                }
            }
        }
        if (folded.isEmpty()) {
            return;
        }
        try {
            writer.accept(new ArrayList<>(folded.values()));
        } catch (Throwable t) {
            for (TrackedPeerSession session : collected) {
                synchronized (session) {
                    session.recordingDirty = true;
                }
            }
            throw t;
        }
    }

    public void flushDailySessionFlags(@NotNull Consumer<List<PeerConnectionMetricsTrackEntity>> writer) {
        List<Map.Entry<SessionDayKey, String>> drained = new ArrayList<>();
        for (SessionDayKey key : dailySessionFlags.keySet()) {
            String flags = dailySessionFlags.remove(key);
            if (flags != null) {
                drained.add(Map.entry(key, flags));
            }
        }
        if (drained.isEmpty()) {
            return;
        }
        List<PeerConnectionMetricsTrackEntity> entities = new ArrayList<>(drained.size());
        for (Map.Entry<SessionDayKey, String> entry : drained) {
            SessionDayKey key = entry.getKey();
            PeerConnectionMetricsTrackEntity entity = new PeerConnectionMetricsTrackEntity();
            entity.setTimeframeAt(key.timeframeAt());
            entity.setDownloader(key.downloaderId());
            entity.setLastFlags(entry.getValue());
            entities.add(entity);
        }
        try {
            writer.accept(entities);
        } catch (Throwable t) {
            for (Map.Entry<SessionDayKey, String> entry : drained) {
                dailySessionFlags.putIfAbsent(entry.getKey(), entry.getValue());
            }
            throw t;
        }
    }

    public @Nullable TrackedPeerSession getSession(@NotNull String downloaderId, @NotNull String infoHash, @NotNull String ip, int port) {
        return sessionCache.getIfPresent(new SessionKey(downloaderId, infoHash, ip, port));
    }

    public record SessionKey(String downloaderId, String infoHash, String ip, int port) {
    }

    private record SessionDayKey(OffsetDateTime timeframeAt, String downloaderId, String infoHash, String ip, int port) {
    }

    private record RecordingFoldKey(String downloaderId, String infoHash, String ip) {
    }

    @Getter
    public static final class TrackedPeerSession {
        private final String downloaderId;
        private final String infoHash;
        private final String ipStr;
        private final int port;
        private final OffsetDateTime firstTimeSeen;
        private OffsetDateTime recordingTimestamp;
        private TorrentWrapper latestTorrentWrapper;
        private PeerWrapper latestPeerWrapper;
        private boolean recordingDirty;

        private TrackedPeerSession(String downloaderId, String infoHash, String ipStr, int port, OffsetDateTime firstTimeSeen) {
            this.downloaderId = downloaderId;
            this.infoHash = infoHash;
            this.ipStr = ipStr;
            this.port = port;
            this.firstTimeSeen = firstTimeSeen;
        }
    }
}
