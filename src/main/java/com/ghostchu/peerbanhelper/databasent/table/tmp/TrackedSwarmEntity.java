package com.ghostchu.peerbanhelper.databasent.table.tmp;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.ghostchu.peerbanhelper.databasent.driver.common.JsonTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.table.AbstractCanDirtyEntity;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

@EqualsAndHashCode(callSuper = true)
@AllArgsConstructor
@NoArgsConstructor
@Data
@Accessors(chain = true)
@TableName(value = "tracked_swarm", autoResultMap = true)
public final class TrackedSwarmEntity extends AbstractCanDirtyEntity implements Serializable { // 需要创建为临时表
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField(value = "ip")
    private InetAddress ip;
    @TableField(value = "port")
    private int port;
    @TableField(value = "info_hash")
    private String infoHash;
    @TableField(value = "torrent_is_private")
    private Boolean torrentIsPrivate;
    @TableField(value = "torrent_size")
    private long torrentSize;
    @TableField(value = "downloader")
    private String downloader;
    @TableField(value = "downloader_progress")
    private double downloaderProgress;
    @TableField(value = "peer_id")
    private String peerId;
    @TableField(value = "client_name")
    private String clientName;
    @TableField(value = "peer_progress")
    private double peerProgress;
    @TableField(value = "uploaded")
    private long uploaded;
    @TableField(value = "uploaded_offset")
    private long uploadedOffset;
    @TableField(value = "upload_speed")
    private long uploadSpeed;
    @TableField(value = "downloaded")
    private long downloaded;
    @TableField(value = "downloaded_offset")
    private long downloadedOffset;
    @TableField(value = "download_speed")
    private long downloadSpeed;
    @TableField(value = "last_flags")
    private String lastFlags;
    @TableField(value = "first_time_seen")
    private OffsetDateTime firstTimeSeen;
    @TableField(value = "last_time_seen")
    private OffsetDateTime lastTimeSeen;
    @TableField(value = "download_speed_max")
    private long downloadSpeedMax;
    @TableField(value = "upload_speed_max")
    private long uploadSpeedMax;
    @TableField(value = "extensions", typeHandler = JsonTypeHandlerForwarder.class)
    private List<String> extensions;


    public TrackedSwarmEntity snapshot() {
        return new TrackedSwarmEntity(id, ip, port, infoHash, torrentIsPrivate, torrentSize, downloader,
                downloaderProgress, peerId, clientName, peerProgress, uploaded, uploadedOffset, uploadSpeed,
                downloaded, downloadedOffset, downloadSpeed, lastFlags, firstTimeSeen, lastTimeSeen,
                downloadSpeedMax, uploadSpeedMax, extensions);
    }

    public void setId(Long id) {
        if (Objects.equals(this.id, id)) return;
        this.id = id;
        setDirty(true);
    }

    public void setIp(InetAddress ip) {
        if (Objects.equals(this.ip, ip)) return;
        this.ip = ip;
        setDirty(true);
    }

    public void setPort(int port) {
        if (this.port == port) return;
        this.port = port;
        setDirty(true);
    }

    public void setInfoHash(String infoHash) {
        if (Objects.equals(this.infoHash, infoHash)) return;
        this.infoHash = infoHash;
        setDirty(true);
    }

    public void setTorrentIsPrivate(Boolean torrentIsPrivate) {
        if (Objects.equals(this.torrentIsPrivate, torrentIsPrivate)) return;
        this.torrentIsPrivate = torrentIsPrivate;
        setDirty(true);
    }

    public void setTorrentSize(long torrentSize) {
        if (this.torrentSize == torrentSize) return;
        this.torrentSize = torrentSize;
        setDirty(true);
    }

    public void setDownloader(String downloader) {
        if (Objects.equals(this.downloader, downloader)) return;
        this.downloader = downloader;
        setDirty(true);
    }

    public void setDownloaderProgress(double downloaderProgress) {
        if (Double.compare(this.downloaderProgress, downloaderProgress) == 0) return;
        this.downloaderProgress = downloaderProgress;
        setDirty(true);
    }

    public void setPeerId(String peerId) {
        if (Objects.equals(this.peerId, peerId)) return;
        this.peerId = peerId;
        setDirty(true);
    }

    public void setClientName(String clientName) {
        if (Objects.equals(this.clientName, clientName)) return;
        this.clientName = clientName;
        setDirty(true);
    }

    public void setPeerProgress(double peerProgress) {
        if (Double.compare(this.peerProgress, peerProgress) == 0) return;
        this.peerProgress = peerProgress;
        setDirty(true);
    }

    public void setUploaded(long uploaded) {
        if (this.uploaded == uploaded) return;
        this.uploaded = uploaded;
        setDirty(true);
    }

    public void setUploadedOffset(long uploadedOffset) {
        if (this.uploadedOffset == uploadedOffset) return;
        this.uploadedOffset = uploadedOffset;
        setDirty(true);
    }

    public void setUploadSpeed(long uploadSpeed) {
        if (this.uploadSpeed == uploadSpeed) return;
        this.uploadSpeed = uploadSpeed;
        setDirty(true);
    }

    public void setDownloaded(long downloaded) {
        if (this.downloaded == downloaded) return;
        this.downloaded = downloaded;
        setDirty(true);
    }

    public void setDownloadedOffset(long downloadedOffset) {
        if (this.downloadedOffset == downloadedOffset) return;
        this.downloadedOffset = downloadedOffset;
        setDirty(true);
    }

    public void setDownloadSpeed(long downloadSpeed) {
        if (this.downloadSpeed == downloadSpeed) return;
        this.downloadSpeed = downloadSpeed;
        setDirty(true);
    }

    public void setLastFlags(String lastFlags) {
        if (Objects.equals(this.lastFlags, lastFlags)) return;
        this.lastFlags = lastFlags;
        setDirty(true);
    }

    public void setFirstTimeSeen(OffsetDateTime firstTimeSeen) {
        if (Objects.equals(this.firstTimeSeen, firstTimeSeen)) return;
        this.firstTimeSeen = firstTimeSeen;
        setDirty(true);
    }

    public void setLastTimeSeen(OffsetDateTime lastTimeSeen) {
        if (Objects.equals(this.lastTimeSeen, lastTimeSeen)) return;
        this.lastTimeSeen = lastTimeSeen;
        setDirty(true);
    }

    public void setDownloadSpeedMax(long downloadSpeedMax) {
        if (this.downloadSpeedMax == downloadSpeedMax) return;
        this.downloadSpeedMax = downloadSpeedMax;
        setDirty(true);
    }

    public void setUploadSpeedMax(long uploadSpeedMax) {
        if (this.uploadSpeedMax == uploadSpeedMax) return;
        this.uploadSpeedMax = uploadSpeedMax;
        setDirty(true);
    }

    public void setExtensions(List<String> extensions) {
        if (Objects.equals(this.extensions, extensions)) return;
        this.extensions = extensions;
        setDirty(true);
    }
}
