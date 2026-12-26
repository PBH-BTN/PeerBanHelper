package com.ghostchu.peerbanhelper.downloader.impl.deluge;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.bittorrent.tracker.Tracker;
import com.ghostchu.peerbanhelper.bittorrent.tracker.TrackerImpl;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.downloader.AbstractDownloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderLoginResult;
import com.ghostchu.peerbanhelper.downloader.DownloaderSpeedLimiter;
import com.ghostchu.peerbanhelper.downloader.DownloaderStatistics;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.ghostchu.peerbanhelper.util.StrUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.util.traversal.NatAddressProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import com.ghostchu.peerbanhelper.wrapper.BanMetadata;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.google.common.collect.ImmutableList;
import com.google.gson.JsonObject;
import inet.ipaddr.IPAddress;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.SneakyThrows;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import raccoonfink.deluge.DelugeException;
import raccoonfink.deluge.DelugeServer;
import raccoonfink.deluge.requests.ConfigRequest;
import raccoonfink.deluge.responses.DelugeListMethodsResponse;
import raccoonfink.deluge.responses.PBHActiveTorrentsResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.List;

public final class Deluge extends AbstractDownloader {
    private static final List<String> MUST_HAVE_METHODS = ImmutableList.of(
            "peerbanhelperadapter.replace_blocklist",
            "peerbanhelperadapter.unban_ips",
            "peerbanhelperadapter.get_active_torrents_info",
            "peerbanhelperadapter.ban_ips"
    );
    private final DelugeServer client;
    private final Config config;
    private volatile Set<String> methods = Set.of();
    private Set<String> confirmedBans;
    private String revision;

    public Deluge(String id, Config config, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        super(id, alertManager, natAddressProvider);
        this.config = config;
        this.client = new DelugeServer(config.getEndpoint() + config.getRpcUrl(), config.getPassword(), config.isVerifySsl(), httpUtil, null, null);
    }

    @Override
    public @NotNull String getName() {
        return config.getName();
    }

    public static Deluge loadFromConfig(String id, ConfigurationSection section, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        Config config = Config.readFromYaml(section, id);
        return new Deluge(id, config, alertManager, httpUtil, natAddressProvider);
    }

    public static Deluge loadFromConfig(String id, JsonObject section, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        Config config = JsonUtil.getGson().fromJson(section.toString(), Config.class);
        return new Deluge(id, config, alertManager, httpUtil, natAddressProvider);
    }

    @Override
    public @NotNull JsonObject saveDownloaderJson() {
        return JsonUtil.getGson().toJsonTree(config).getAsJsonObject();
    }

    @Override
    public @NotNull YamlConfiguration saveDownloader() {
        return config.saveToYaml();
    }

    @Override
    public @NotNull String getEndpoint() {
        return config.getEndpoint();
    }

    @Override
    public @NotNull String getType() {
        return "Deluge";
    }

    @Override
    public boolean isPaused() {
        return config.isPaused();
    }

    @Override
    public void setPaused(boolean paused) {
        super.setPaused(paused);
        config.setPaused(paused);
    }

    @Override
    public int getMaxConcurrentPeerRequestSlots() {
        return ExternalSwitch.parseInt("pbh.downloader.Deluge.maxConcurrentPeerRequestSlots", 32);
    }

    @Override
    public DownloaderLoginResult login0() {
        try {
            if (!this.client.login().isLoggedIn()) {
                return new DownloaderLoginResult(DownloaderLoginResult.Status.INCORRECT_CREDENTIAL, new TranslationComponent(Lang.DOWNLOADER_LOGIN_INCORRECT_CRED));
            }
            DelugeListMethodsResponse listMethodsResponse = this.client.listMethods();
            methods = Set.copyOf(listMethodsResponse.getDelugeSupportedMethods());
            if (!methods.containsAll(MUST_HAVE_METHODS)) {
                return new DownloaderLoginResult(DownloaderLoginResult.Status.MISSING_COMPONENTS, new TranslationComponent(Lang.DOWNLOADER_DELUGE_PLUGIN_NOT_INSTALLED));
            }
            return new DownloaderLoginResult(DownloaderLoginResult.Status.SUCCESS, new TranslationComponent(Lang.STATUS_TEXT_OK));
        } catch (DelugeException e) {
            return new DownloaderLoginResult(DownloaderLoginResult.Status.EXCEPTION, new TranslationComponent(Lang.DOWNLOADER_LOGIN_IO_EXCEPTION, e.getClass().getName() + ": " + e.getMessage()));
        }
    }

    @Override
    public @NotNull List<DownloaderFeatureFlag> getFeatureFlags() {
        var flags = new ArrayList<DownloaderFeatureFlag>();
        flags.add(DownloaderFeatureFlag.UNBAN_IP);
        if (methods.contains("peerbanhelperadapter.get_session_totals")) {
            flags.add(DownloaderFeatureFlag.TRAFFIC_STATS);
        }
        if (methods.contains("peerbanhelperadapter.get_network_config")
                && methods.contains("peerbanhelperadapter.set_network_config")) {
            flags.add(DownloaderFeatureFlag.LIVE_UPDATE_BT_PROTOCOL_PORT);
        }
        if (methods.contains("peerbanhelperadapter.update_blocklist")) {
            flags.add(DownloaderFeatureFlag.RANGE_BAN_IP);
        }
        return flags;
    }

    @Override
    public @NotNull List<? extends Torrent> getTorrents() {
        return fetchTorrents(true);
    }

    @Override
    public @NotNull List<? extends Torrent> getAllTorrents() {
        return fetchTorrents(false);
    }

    @SneakyThrows
    private List<Torrent> fetchTorrents(boolean activeOnly) {
        var response = !activeOnly && methods.contains("peerbanhelperadapter.get_torrents_info")
                ? client.getAllTorrents() : client.getActiveTorrents();
        List<Torrent> torrents = new ArrayList<>();
        for (var entry : response.getActiveTorrents()) {
            if (activeOnly && config.isIgnorePrivate() && Boolean.TRUE.equals(entry.getPriv())) {
                continue;
            }
            List<Peer> peers = new ArrayList<>();
            for (PBHActiveTorrentsResponse.ActiveTorrentsResponseDTO.PeersDTO peer : entry.getPeers()) {
                if (peer.getIp() == null || peer.getIp().isBlank() || peer.getPort() == null
                        || peer.getPort() <= 0 || peer.getPort() > 65535) {
                    continue;
                }
                var peerId = StrUtil.toStringHex(peer.getPeerId());
                if (peerId.length() > 8) {
                    peerId = peerId.substring(0, 8);
                }
                DelugePeer delugePeer = new DelugePeer(
                        addressTranslate(new PeerAddress(peer.getIp(), peer.getPort(), peer.getIp())),
                        peerId,
                        peer.getClientName(),
                        peer.getTotalDownload(),
                        peer.getPayloadDownSpeed(),
                        peer.getTotalUpload(),
                        peer.getPayloadUpSpeed(),
                        peer.getProgressPpm() != null ? peer.getProgressPpm() / 1_000_000.0d : peer.getProgress(),
                        parsePeerFlag(peer.getFlags(), peer.getSource()),
                        peer.getExtensions()
                );
                peers.add(delugePeer);
            }
            Torrent torrent = new DelugeTorrent(
                    entry.getId(),
                    entry.getName(),
                    entry.getInfoHash(),
                    entry.getProgress() / 100.0d,
                    entry.getSize(),
                    entry.getCompletedSize(),
                    entry.getUploadPayloadRate(),
                    entry.getDownloadPayloadRate(),
                    peers,
                    entry.getPriv() != null && entry.getPriv()
            );
            torrents.add(torrent);
        }
        return torrents;
    }

    @Override
    public @NotNull List<? extends Peer> getPeers(@NotNull Torrent torrent) {
        if (!(torrent instanceof DelugeTorrent delugeTorrent)) {
            throw new IllegalStateException("The torrent object not a instance of DelugeTorrent");
        }
        return delugeTorrent.getPeers();
    }

    @Override
    @SneakyThrows
    public @NotNull List<? extends Tracker> getTrackers(@NotNull Torrent torrent) {
        var groups = new TreeMap<Integer, List<String>>();
        for (var entry : client.getTrackers(torrent.getId())) {
            groups.computeIfAbsent(entry.tier(), ignored -> new ArrayList<>()).add(entry.url());
        }
        return groups.values().stream().map(TrackerImpl::new).toList();
    }

    @Override
    @SneakyThrows
    public void setTrackers(@NotNull Torrent torrent, @NotNull List<? extends Tracker> trackers) {
        List<DelugeServer.TrackerEntry> entries = new ArrayList<>();
        for (int tier = 0; tier < trackers.size(); tier++) {
            for (String url : trackers.get(tier).getTrackersInGroup()) {
                entries.add(new DelugeServer.TrackerEntry(url, tier));
            }
        }
        client.setTrackers(torrent.getId(), entries);
    }

    @SneakyThrows
    @Override
    public synchronized void setBanList(@NotNull Collection<IPAddress> fullList, @Nullable Collection<BanMetadata> added,
                                        @Nullable Collection<BanMetadata> removed, boolean applyFullList) {
        boolean ranges = methods.contains("peerbanhelperadapter.update_blocklist");
        boolean incremental = config.isIncrementBan() && !applyFullList && added != null && removed != null;
        // Diff the mapped sets. Multiple addresses can share a remapped subnet.
        Set<String> desired = fullList.stream().flatMap(ip -> remapBanListAddress(ip, ranges).stream())
                .map(Deluge::formatAddress).collect(Collectors.toSet());
        Set<String> previous = confirmedBans;
        confirmedBans = null;
        String previousRevision = revision;
        revision = null;
        if (incremental && ranges && previousRevision != null) {
            revision = client.updateBlocklist(difference(desired, previous),
                    difference(previous, desired), previousRevision);
        } else if (incremental && !ranges && removed.isEmpty() && previous != null
                && desired.containsAll(previous)) {
            client.banPeers(List.copyOf(difference(desired, previous)));
            confirmedBans = desired;
            return;
        }
        if (revision == null) {
            revision = client.replaceBlocklist(desired);
        }
        confirmedBans = desired;
    }

    private static Set<String> difference(Set<String> left, Set<String> right) {
        Set<String> result = new HashSet<>(left);
        result.removeAll(right);
        return result;
    }

    private static String formatAddress(IPAddress address) {
        String lower = address.getLower().withoutPrefixLength().toCompressedString();
        if (!address.isMultiple()) return lower;
        Integer prefix = address.getPrefixLengthForSingleBlock();
        if (prefix == null) {
            throw new IllegalArgumentException("Expected a single CIDR block: " + address);
        }
        return lower + "/" + prefix;
    }

    @Override
    @SneakyThrows
    public @NotNull DownloaderStatistics getStatistics() {
        if (!methods.contains("peerbanhelperadapter.get_session_totals")) {
            return new DownloaderStatistics(0, 0);
        }
        var dto = client.queryStatistics().getStatistics();
        return new DownloaderStatistics(dto.getTotalPayloadUpload(), dto.getTotalPayloadDownload());
    }

    @Override
    @SneakyThrows
    public @NotNull DownloaderSpeedLimiter getSpeedLimiter() {
        var limits = client.getConfig().getConfig();
        // Deluge accepts fractional KiB/s and uses -1 for unlimited.
        return new DownloaderSpeedLimiter(Math.max(0, Math.round(limits.getMaxUploadSpeed() * 1024)),
                Math.max(0, Math.round(limits.getMaxDownloadSpeed() * 1024)));
    }

    @Override
    @SneakyThrows
    public void setSpeedLimiter(@NotNull DownloaderSpeedLimiter speedLimiter) {
        var limits = new ConfigRequest();
        limits.setMaxDownloadSpeed(speedLimiter.isDownloadUnlimited() ? -1 : speedLimiter.download() / 1024.0);
        limits.setMaxUploadSpeed(speedLimiter.isUploadUnlimited() ? -1 : speedLimiter.upload() / 1024.0);
        client.setConfig(limits);
    }

    @Override
    @SneakyThrows
    public int getBTProtocolPort() {
        return methods.contains("peerbanhelperadapter.get_network_config") ? client.getListenPort() : 0;
    }

    @Override
    @SneakyThrows
    public void setBTProtocolPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid listen port: " + port);
        }
        if (!methods.contains("peerbanhelperadapter.set_network_config")) {
            throw new UnsupportedOperationException("Deluge adapter does not support changing the listen port");
        }
        client.setListenPort(port);
    }

    @Override
    public void close() {

    }

    private PeerFlag parsePeerFlag(int peerFlag, int sourceFlag) {
        boolean interesting = (peerFlag & (1 << 0)) != 0;
        boolean choked = (peerFlag & (1 << 1)) != 0;
        boolean remoteInterested = (peerFlag & (1 << 2)) != 0;
        boolean remoteChoked = (peerFlag & (1 << 3)) != 0;
        boolean supportsExtensions = (peerFlag & (1 << 4)) != 0;
        boolean outgoingConnection = (peerFlag & (1 << 5)) != 0;
        boolean localConnection = outgoingConnection; // libtorrent aliases local_connection to outgoing_connection
        boolean handshake = (peerFlag & (1 << 6)) != 0;
        boolean connecting = (peerFlag & (1 << 7)) != 0;
        boolean onParole = (peerFlag & (1 << 9)) != 0;
        boolean seed = (peerFlag & (1 << 10)) != 0;
        boolean optimisticUnchoke = (peerFlag & (1 << 11)) != 0;
        boolean snubbed = (peerFlag & (1 << 12)) != 0;
        boolean uploadOnly = (peerFlag & (1 << 13)) != 0;
        boolean endGameMode = (peerFlag & (1 << 14)) != 0;
        boolean holePunched = (peerFlag & (1 << 15)) != 0;
        boolean i2pSocket = (peerFlag & (1 << 16)) != 0;
        boolean utpSocket = (peerFlag & (1 << 17)) != 0;
        boolean sslSocket = (peerFlag & (1 << 18)) != 0;
        boolean rc4Encrypted = (peerFlag & (1 << 19)) != 0;
        boolean plainTextEncrypted = (peerFlag & (1 << 20)) != 0;

        boolean tracker = (sourceFlag & (1 << 0)) != 0;
        boolean dht = (sourceFlag & (1 << 1)) != 0;
        boolean pex = (sourceFlag & (1 << 2)) != 0;
        boolean lsd = (sourceFlag & (1 << 3)) != 0;
        boolean resumeData = (sourceFlag & (1 << 4)) != 0;
        boolean incoming = (sourceFlag & (1 << 5)) != 0;

        return new PeerFlag(interesting, choked, remoteInterested, remoteChoked, supportsExtensions, outgoingConnection, localConnection, handshake,
                connecting, onParole, seed, optimisticUnchoke, snubbed, uploadOnly, endGameMode, holePunched, i2pSocket, utpSocket, sslSocket,
                rc4Encrypted, plainTextEncrypted, tracker, dht, pex, lsd, resumeData, incoming);
    }

    @NoArgsConstructor
    @Data
    public static class Config {
        @ApiField(value = "Display name used to identify the downloader in PeerBanHelper", nullable = true)
        private String name;
        @ApiField(value = "Downloader type. Both deluge and deluge are accepted case-insensitively", required = true)
        private String type;
        @ApiField(value = "Base URL of the Deluge Web UI, before the RPC path", nullable = true)
        private String endpoint;
        @ApiField(value = "Password for the downloader Web UI or RPC service", nullable = true)
        private String password;
        @ApiField("Verify TLS certificates for HTTPS connections")
        private boolean verifySsl;
        @ApiField(value = "RPC path appended to the endpoint, typically /json", nullable = true)
        private String rpcUrl;
        @ApiField("Apply individual new bans when an incremental update is possible")
        private boolean incrementBan;
        @ApiField("Exclude private torrents from peer monitoring")
        private boolean ignorePrivate;
        @ApiField("Pause PeerBanHelper monitoring for this downloader")
        private boolean paused;

        public static Config readFromYaml(ConfigurationSection section, String alternativeName) {
            Config config = new Config();
            config.setType("deluge");
            config.setName(section.getString("name", alternativeName));
            config.setEndpoint(section.getString("endpoint", ""));
            if (config.getEndpoint().endsWith("/")) { // 浏览器复制党 workaround 一下， 避免连不上的情况
                config.setEndpoint(config.getEndpoint().substring(0, config.getEndpoint().length() - 1));
            }
            config.setPassword(section.getString("password", ""));
            config.setRpcUrl(section.getString("rpc-url", "/json"));
            config.setVerifySsl(section.getBoolean("verify-ssl", true));
            config.setIncrementBan(section.getBoolean("increment-ban", true));
            config.setIgnorePrivate(section.getBoolean("ignore-private", false));
            config.setPaused(section.getBoolean("paused", false));
            return config;
        }

        public YamlConfiguration saveToYaml() {
            YamlConfiguration section = new YamlConfiguration();
            section.set("type", "deluge");
            section.set("name", name);
            section.set("endpoint", endpoint);
            section.set("password", password);
            section.set("rpc-url", rpcUrl);
            section.set("increment-ban", incrementBan);
            section.set("verify-ssl", verifySsl);
            section.set("ignore-private", ignorePrivate);
            section.set("paused", paused);
            return section;
        }
    }
}
