package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.databasent.table.HistoryEntity;
import com.ghostchu.peerbanhelper.downloader.DownloaderBasicInfo;
import com.ghostchu.peerbanhelper.downloader.DownloaderManagerImpl;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.net.InetAddress;
import java.time.OffsetDateTime;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

@AllArgsConstructor
@NoArgsConstructor
@Data
public final class BanLogDTO {
    @ApiField(value = "Ban start time in Unix epoch milliseconds", required = true)
    private OffsetDateTime banAt;
    @ApiField(value = "Scheduled ban expiration time in Unix epoch milliseconds", required = true)
    private OffsetDateTime unbanAt;
    @ApiField(value = "Banned peer's IPv4 or IPv6 address", required = true)
    private InetAddress peerIp;
    @ApiField(value = "Peer's port at the time of the ban", required = true)
    private int peerPort;
    @ApiField(value = "BitTorrent peer ID, or null if unavailable", required = true, nullable = true)
    private String peerId;
    @ApiField(value = "Peer's BitTorrent client name, or null if unavailable", required = true, nullable = true)
    private String peerClientName;
    @ApiField(value = "Cumulative bytes the monitored downloader uploaded to the peer. Some downloaders report -1 when unavailable", required = true)
    private long peerUploaded;
    @ApiField(value = "Cumulative bytes the monitored downloader downloaded from the peer. Some downloaders report -1 when unavailable", required = true)
    private long peerDownloaded;
    @ApiField(value = "Fraction of the torrent completed by the peer, with 1 representing completion", required = true)
    private double peerProgress;
    @ApiField(value = "BitTorrent info hash of the torrent", required = true)
    private String torrentInfoHash;
    @ApiField(value = "Torrent name reported by the downloader", required = true)
    private String torrentName;
    @ApiField(value = "Total torrent size in bytes", required = true)
    private long torrentSize;
    @ApiField(value = "Name of the module that recorded the ban", required = true)
    private String module;
    @ApiField(value = "Localized name of the matching rule, or null if unavailable", required = true, nullable = true)
    private String rule;
    @ApiField(value = "Localized explanation of the ban, or null if unavailable", required = true, nullable = true)
    private String description;
    @ApiField(value = "Downloader associated with the ban", required = true)
    private DownloaderBasicInfo downloader;

    public BanLogDTO(String locale, DownloaderManagerImpl downloaderManager, HistoryEntity history, TorrentEntityDTO torrent) {
        this.banAt = history.getBanAt();
        this.unbanAt = history.getUnbanAt();
        this.peerIp = history.getIp();
        this.peerPort = history.getPort();
        this.peerId = history.getPeerId();
        this.peerClientName = history.getPeerClientName();
        this.peerUploaded = history.getPeerUploaded();
        this.peerDownloaded = history.getPeerDownloaded();
        this.peerProgress = history.getPeerProgress();
        this.torrentInfoHash = torrent.infoHash();
        this.torrentName = torrent.name();
        this.torrentSize = torrent.size();
        this.module = history.getModuleName();
        this.rule = tl(locale, history.getRuleName());
        this.description = tl(locale, history.getDescription());
        this.downloader = downloaderManager.getDownloadInfo(history.getDownloader());
    }
}
