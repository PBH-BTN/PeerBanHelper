package com.ghostchu.peerbanhelper.wrapper;

import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public final class TorrentWrapper {
    @ApiField("Downloader-specific torrent identifier")
    private String id;
    @ApiField("Total torrent size in bytes")
    private long size;
    @ApiField("Completed bytes")
    private long completedSize;
    @ApiField("Torrent display name")
    private String name;
    @ApiField("Torrent info hash")
    private String hash;
    @ApiField("Whether the torrent is private")
    private boolean privateTorrent;
    @ApiField("Torrent completion fraction, from 0 to 1")
    private double progress;
    @ApiField("Upload rate in bytes per second")
    private long rtUploadSpeed;
    @ApiField("Download rate in bytes per second")
    private long rtDownloadSpeed;

    public TorrentWrapper(Torrent torrent) {
        this.id = torrent.getId();
        this.size = torrent.getSize();
        this.completedSize = torrent.getCompletedSize();
        this.name = torrent.getName();
        this.hash = torrent.getHash();
        this.privateTorrent = torrent.isPrivate();
        this.progress = torrent.getProgress();
        this.rtDownloadSpeed = torrent.getRtDownloadSpeed();
        this.rtUploadSpeed = torrent.getRtUploadSpeed();
    }
}
