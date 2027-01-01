package com.ghostchu.peerbanhelper.databasent.table;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.Objects;

@EqualsAndHashCode(callSuper = true)
@AllArgsConstructor
@NoArgsConstructor
@Data
@Accessors(chain = true)
@TableName(value = "pcb_address", autoResultMap = true)
public final class PCBAddressEntity extends AbstractCanDirtyEntity implements Serializable, CanDirty {
    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField(value = "ip")
    private InetAddress ip;
    @TableField(value = "port")
    private int port;
    @TableField(value = "torrent_id")
    private String torrentId;
    @TableField(value = "last_report_progress")
    private double lastReportProgress;
    @TableField(value = "last_report_uploaded")
    private long lastReportUploaded;
    @TableField(value = "tracking_uploaded_increase_total")
    private long trackingUploadedIncreaseTotal;
    @TableField(value = "rewind_counter")
    private int rewindCounter;
    @TableField(value = "progress_difference_counter")
    private int progressDifferenceCounter;
    @TableField(value = "first_time_seen")
    private OffsetDateTime firstTimeSeen;
    @TableField(value = "last_time_seen")
    private OffsetDateTime lastTimeSeen;
    @TableField(value = "downloader")
    private String downloader;
    @TableField(value = "ban_delay_window_end_at")
    private OffsetDateTime banDelayWindowEndAt;
    @TableField(value = "fast_pcb_test_execute_at")
    private OffsetDateTime fastPcbTestExecuteAt;
    @TableField(value = "last_torrent_completed_size")
    private long lastTorrentCompletedSize;

    public PCBAddressEntity snapshot() {
        return new PCBAddressEntity(id, ip, port, torrentId, lastReportProgress, lastReportUploaded,
                trackingUploadedIncreaseTotal, rewindCounter, progressDifferenceCounter, firstTimeSeen,
                lastTimeSeen, downloader, banDelayWindowEndAt, fastPcbTestExecuteAt, lastTorrentCompletedSize);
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

    public void setTorrentId(String torrentId) {
        if (Objects.equals(this.torrentId, torrentId)) return;
        this.torrentId = torrentId;
        setDirty(true);
    }

    public void setLastReportProgress(double lastReportProgress) {
        if (Double.compare(this.lastReportProgress, lastReportProgress) == 0) return;
        this.lastReportProgress = lastReportProgress;
        setDirty(true);
    }

    public void setLastReportUploaded(long lastReportUploaded) {
        if (this.lastReportUploaded == lastReportUploaded) return;
        this.lastReportUploaded = lastReportUploaded;
        setDirty(true);
    }

    public void setTrackingUploadedIncreaseTotal(long trackingUploadedIncreaseTotal) {
        if (this.trackingUploadedIncreaseTotal == trackingUploadedIncreaseTotal) return;
        this.trackingUploadedIncreaseTotal = trackingUploadedIncreaseTotal;
        setDirty(true);
    }

    public void setRewindCounter(int rewindCounter) {
        if (this.rewindCounter == rewindCounter) return;
        this.rewindCounter = rewindCounter;
        setDirty(true);
    }

    public void setProgressDifferenceCounter(int progressDifferenceCounter) {
        if (this.progressDifferenceCounter == progressDifferenceCounter) return;
        this.progressDifferenceCounter = progressDifferenceCounter;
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

    public void setDownloader(String downloader) {
        if (Objects.equals(this.downloader, downloader)) return;
        this.downloader = downloader;
        setDirty(true);
    }

    public void setBanDelayWindowEndAt(OffsetDateTime banDelayWindowEndAt) {
        if (Objects.equals(this.banDelayWindowEndAt, banDelayWindowEndAt)) return;
        this.banDelayWindowEndAt = banDelayWindowEndAt;
        setDirty(true);
    }

    public void setFastPcbTestExecuteAt(OffsetDateTime fastPcbTestExecuteAt) {
        if (Objects.equals(this.fastPcbTestExecuteAt, fastPcbTestExecuteAt)) return;
        this.fastPcbTestExecuteAt = fastPcbTestExecuteAt;
        setDirty(true);
    }

    public void setLastTorrentCompletedSize(long lastTorrentCompletedSize) {
        if (this.lastTorrentCompletedSize == lastTorrentCompletedSize) return;
        this.lastTorrentCompletedSize = lastTorrentCompletedSize;
        setDirty(true);
    }

}
