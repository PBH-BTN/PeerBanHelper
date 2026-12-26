package com.ghostchu.peerbanhelper.wrapper;

import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public final class PeerWrapper {
    @ApiField("Peer network endpoint")
    private PeerAddress address;
    @ApiField(value = "IP address as reported by the downloader", nullable = true)
    private String rawIp;
    @ApiField(value = "BitTorrent peer ID reported by the downloader", nullable = true)
    private String id;
    @ApiField(value = "Client name reported by the downloader", nullable = true)
    private String clientName;
    @ApiField("Bytes downloaded from the peer")
    private long downloaded;
    @ApiField("Download rate from the peer in bytes per second")
    private long downloadSpeed;
    @ApiField("Bytes uploaded to the peer")
    private long uploaded;
    @ApiField("Upload rate to the peer in bytes per second")
    private long uploadSpeed;
    @ApiField("Peer completion fraction, from 0 to 1")
    private double progress;
    @ApiField(value = "Connection flags in libtorrent notation, if available", nullable = true)
    private String flags;
    @ApiField(value = "Supported BitTorrent extensions reported by the downloader", nullable = true)
    private List<String> extensions;

    public PeerWrapper(Peer peer) {
        this.id = peer.getPeerId();
        this.rawIp = peer.getPeerAddress().getDownloaderRawIp();
        this.address = peer.getPeerAddress();
        this.clientName = peer.getClientName();
        this.downloaded = peer.getDownloaded();
        this.downloadSpeed = peer.getDownloadSpeed();
        this.uploaded = peer.getUploaded();
        this.uploadSpeed = peer.getUploadSpeed();
        this.progress = peer.getProgress();
        this.flags = peer.getFlags() == null ? null : peer.getFlags().getLtStdString();
        this.extensions = peer.getExtensions();
    }

    public PeerAddress toPeerAddress() {
        return new PeerAddress(address.getIp(), address.getPort(), rawIp);
    }
}
