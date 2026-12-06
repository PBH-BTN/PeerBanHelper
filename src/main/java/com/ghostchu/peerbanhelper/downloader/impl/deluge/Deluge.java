package com.ghostchu.peerbanhelper.downloader.impl.deluge;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.bittorrent.tracker.Tracker;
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
import org.slf4j.Logger;
import raccoonfink.deluge.DelugeException;
import raccoonfink.deluge.DelugeServer;
import raccoonfink.deluge.requests.ConfigRequest;
import raccoonfink.deluge.responses.ConfigResponse;
import raccoonfink.deluge.responses.DelugeListMethodsResponse;
import raccoonfink.deluge.responses.PBHActiveTorrentsResponse;
import raccoonfink.deluge.responses.PBHStatisticsResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

public final class Deluge extends AbstractDownloader {
    private static final Logger log = org.slf4j.LoggerFactory.getLogger(Deluge.class);
    private static final List<String> MUST_HAVE_METHODS = ImmutableList.of(
            "peerbanhelperadapter.replace_blocklist",
            "peerbanhelperadapter.unban_ips",
            "peerbanhelperadapter.get_active_torrents_info",
            "peerbanhelperadapter.ban_ips"
    );
    private final DelugeServer client;
    private final Config config;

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
            if (!new HashSet<>(listMethodsResponse.getDelugeSupportedMethods()).containsAll(MUST_HAVE_METHODS)) {
                return new DownloaderLoginResult(DownloaderLoginResult.Status.MISSING_COMPONENTS, new TranslationComponent(Lang.DOWNLOADER_DELUGE_PLUGIN_NOT_INSTALLED));
            }
            return new DownloaderLoginResult(DownloaderLoginResult.Status.SUCCESS, new TranslationComponent(Lang.STATUS_TEXT_OK));
        } catch (DelugeException e) {
            return new DownloaderLoginResult(DownloaderLoginResult.Status.EXCEPTION, new TranslationComponent(Lang.DOWNLOADER_LOGIN_IO_EXCEPTION, e.getClass().getName() + ": " + e.getMessage()));
        }
    }

    @Override
    public @NotNull List<? extends Torrent> getTorrents() {
        List<Torrent> torrents = new ArrayList<>();
        try {
            for (PBHActiveTorrentsResponse.ActiveTorrentsResponseDTO activeTorrent : this.client.getActiveTorrents().getActiveTorrents()) {
                List<Peer> peers = new ArrayList<>();
                for (PBHActiveTorrentsResponse.ActiveTorrentsResponseDTO.PeersDTO peer : activeTorrent.getPeers()) {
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
                            peer.getProgress() / 100.0d,
                            parsePeerFlag(peer.getFlags(), peer.getSource())
                    );
                    if (delugePeer.getPeerAddress().getIp() != null && !delugePeer.getPeerAddress().getIp().isBlank()) {
                        peers.add(delugePeer);
                    }
                }
                Torrent torrent = new DelugeTorrent(
                        activeTorrent.getId(),
                        activeTorrent.getName(),
                        activeTorrent.getInfoHash(),
                        activeTorrent.getProgress() / 100.0d,
                        activeTorrent.getSize(),
                        activeTorrent.getCompletedSize(),
                        activeTorrent.getUploadPayloadRate(),
                        activeTorrent.getDownloadPayloadRate(),
                        peers,
                        activeTorrent.getPriv() != null && activeTorrent.getPriv()
                );
                torrents.add(torrent);
            }
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
        return torrents;
    }

    @Override
    public @NotNull List<? extends Torrent> getAllTorrents() {
        return getTorrents();
    }

    @Override
    public @NotNull List<? extends Peer> getPeers(@NotNull Torrent torrent) {
        if (!(torrent instanceof DelugeTorrent delugeTorrent)) {
            throw new IllegalStateException("The torrent object not a instance of DelugeTorrent");
        }
        return delugeTorrent.getPeers();
    }

    @Override
    public @NotNull List<? extends Tracker> getTrackers(@NotNull Torrent torrent) {
        return List.of();
    }

    @Override
    public void setTrackers(@NotNull Torrent torrent, @NotNull List<? extends Tracker> trackers) {

    }

    @SneakyThrows
    @Override
    public void setBanList(@NotNull Collection<IPAddress> fullList, @Nullable Collection<BanMetadata> added, @Nullable Collection<BanMetadata> removed, boolean applyFullList) {
        if (removed != null && removed.isEmpty() && added != null && config.isIncrementBan() && !applyFullList) {
            setBanListIncrement(added);
        } else {
            setBanListFull(fullList);
        }
    }

    private void setBanListFull(Collection<IPAddress> fullList) {
        try {
            this.client.replaceBannedPeers(fullList.stream().flatMap(ipaddr -> remapBanListAddress(ipaddr).stream().map(IPAddress::toCompressedString)).distinct().toList());
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
    }

    private void setBanListIncrement(Collection<BanMetadata> added) {
        try {
            this.client.banPeers(added.stream().flatMap(bm -> remapBanListAddress(bm.getPeer().getAddress().getAddress()).stream().map(IPAddress::toCompressedString)).distinct().toList());
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
    }

    @Override
    public @NotNull DownloaderStatistics getStatistics() {
        try {
            PBHStatisticsResponse resp = this.client.queryStatistics();
            var dto = resp.getStatistics();
            return new DownloaderStatistics(dto.getTotalPayloadUpload(), dto.getTotalPayloadDownload());
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
        return new DownloaderStatistics(0, 0);
    }

    /**
     * 获取当前下载器的限速配置
     *
     * @return 限速配置，如果不支持或者请求错误，则可能返回 null
     */
    @Override
    public @Nullable DownloaderSpeedLimiter getSpeedLimiter() {
        try {
            ConfigResponse resp = this.client.getConfig();
            var dto = resp.getConfig();
            long downloadLimit = dto.getMaxDownloadSpeed() * 1024; // Deluge 接口的单位是 KB/s
            long uploadLimit = dto.getMaxUploadSpeed() * 1024;
            return new DownloaderSpeedLimiter(uploadLimit, downloadLimit);
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
        return null;
    }

    /**
     * 设置当前下载器的限速配置
     *
     * @param speedLimiter 限速配置
     */
    @Override
    public void setSpeedLimiter(@NotNull DownloaderSpeedLimiter speedLimiter) {
        long uploadLimit = speedLimiter.isUploadUnlimited() ? 0 : speedLimiter.upload() / 1024;
        long downloadLimit = speedLimiter.isDownloadUnlimited() ? 0 : speedLimiter.download() / 1024;
        var config = new ConfigRequest();
        config.setMaxDownloadSpeed(downloadLimit);
        config.setMaxUploadSpeed(uploadLimit);

        try {
            this.client.setConfig(config);
        } catch (DelugeException e) {
            log.error(tlUI(Lang.DOWNLOADER_DELUGE_API_ERROR), e);
        }
    }

    @Override
    public int getBTProtocolPort() {
        return 0;
    }

    @Override
    public void setBTProtocolPort(int port) {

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
        boolean localConnection = (peerFlag & (1 << 6)) != 0;
        boolean handshake = (peerFlag & (1 << 7)) != 0;
        boolean connecting = (peerFlag & (1 << 8)) != 0;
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
        @ApiField(value = "Downloader type. Both deluge and raccoonfink/deluge are accepted case-insensitively", required = true)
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
        @ApiField("Private-torrent filtering preference stored with the configuration")
        private boolean ignorePrivate;
        @ApiField("Pause PeerBanHelper monitoring for this downloader")
        private boolean paused;

        public static Config readFromYaml(ConfigurationSection section, String alternativeName) {
            Config config = new Config();
            config.setType("raccoonfink/deluge");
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
            section.set("type", "raccoonfink/deluge");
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
