package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.qbpbhse;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.DownloaderLastStatus;
import com.ghostchu.peerbanhelper.downloader.DownloaderLoginResult;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.AbstractQbittorrent;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.util.traversal.NatAddressProvider;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.google.gson.JsonObject;
import okhttp3.Request;
import okhttp3.Response;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

public final class QBittorrentPBHSE extends AbstractQbittorrent {
    private final QBittorrentPBHSERuleSync ruleSync;

    private QBittorrentPBHSE(String id, QBittorrentPBHSEConfigImpl config, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        super(id, config, alertManager, httpUtil, natAddressProvider);
        ruleSync = new QBittorrentPBHSERuleSync(httpClient, apiEndpoint, config);
    }

    public static QBittorrentPBHSE loadFromConfig(String id, JsonObject section, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        var config = JsonUtil.getGson().fromJson(section, QBittorrentPBHSEConfigImpl.class);
        return new QBittorrentPBHSE(id, config, alertManager, httpUtil, natAddressProvider);
    }

    public static QBittorrentPBHSE loadFromConfig(String id, ConfigurationSection section, AlertManager alertManager, HTTPUtil httpUtil, NatAddressProvider natAddressProvider) {
        var config = QBittorrentPBHSEConfigImpl.readFromYaml(section, id);
        return new QBittorrentPBHSE(id, config, alertManager, httpUtil, natAddressProvider);
    }

    @Override
    public @NotNull String getType() {
        return "qBittorrent-ShieldEdition";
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
    public DownloaderLoginResult login0() {
        if (getLastStatus() != DownloaderLastStatus.HEALTHY) {
            ruleSync.invalidate();
        }
        return super.login0();
    }

    @Override
    public @NotNull List<? extends Torrent> getTorrents() {
        // A login-only connection test must never publish local rules.
        ruleSync.sync(Main.getProfileConfig());
        return super.getTorrents();
    }

    @Override
    public @NotNull List<? extends Peer> getPeers(@NotNull Torrent torrent) {
        Request request = new Request.Builder().url(apiEndpoint + "/sync/torrentPeers?hash=" + torrent.getId()).build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IllegalStateException(tlUI(Lang.DOWNLOADER_QB_FAILED_REQUEST_PEERS_LIST_IN_TORRENT, response.code(), response.body().string()));
            }
            var peers = JsonUtil.readObject(response.body().string()).getAsJsonObject("peers");
            List<Peer> result = new ArrayList<>();
            for (var entry : peers.entrySet()) {
                String address = entry.getKey();
                if (address.contains(".onion") || address.contains(".i2p")) continue;
                var peer = QBittorrentPBHSEPeer.parse(entry.getValue().getAsJsonObject());
                if (peer.getIp() == null || peer.getIp().isBlank()
                        || "HTTP".equalsIgnoreCase(peer.getConnection())
                        || "HTTPS".equalsIgnoreCase(peer.getConnection())
                        || "Web".equalsIgnoreCase(peer.getConnection())) continue;
                peer.setRawIp(address);
                peer.setPeerAddress(addressTranslate(new PeerAddress(peer.getIp(), peer.getPort(), address)));
                result.add(peer);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
