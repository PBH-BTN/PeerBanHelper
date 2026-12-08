package com.ghostchu.peerbanhelper.wrapper;

import com.ghostchu.peerbanhelper.downloader.DownloaderBasicInfo;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.OffsetDateTime;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;


@Data
@NoArgsConstructor
public final class BakedBanMetadata implements Serializable {
    @ApiField("Downloader on which the peer was banned")
    private DownloaderBasicInfo downloader;
    @ApiField("Torrent associated with the ban")
    private TorrentWrapper torrent;
    @ApiField("Peer snapshot at ban time")
    private PeerWrapper peer;
    @ApiField(value = "Reverse DNS name, if available", nullable = true)
    private String reverseLookup = "N/A";
    @ApiField("Module that issued the ban")
    private String context;
    @ApiField("Start of the ban, in Unix epoch milliseconds")
    private OffsetDateTime banAt;
    @ApiField("Scheduled end of the ban, in Unix epoch milliseconds")
    private OffsetDateTime unbanAt;
    @ApiField("Localized rule that triggered the ban")
    private String rule;
    @ApiField("Localized reason for the ban")
    private String description;
    @ApiField("Whether this ban was issued only to disconnect the peer")
    private boolean banForDisconnect;
    @ApiField(value = "Diagnostic JSON captured from the triggering rule; keys and values depend on the rule", nullable = true)
    private StructuredData<String, Object> structuredData;

    public BakedBanMetadata(String locale, BanMetadata banMetadata) {
        this.downloader = banMetadata.getDownloader();
        this.torrent = banMetadata.getTorrent();
        this.peer = banMetadata.getPeer();
        this.reverseLookup = banMetadata.getReverseLookup();
        this.banForDisconnect = banMetadata.isBanForDisconnect();
        this.structuredData = banMetadata.getStructuredData();
        this.context = banMetadata.getContext();
        this.banAt = banMetadata.getBanAt();
        this.unbanAt = banMetadata.getUnbanAt();
        this.rule = tl(locale, banMetadata.getRule());
        this.description = tl(locale, banMetadata.getDescription());
    }
}
