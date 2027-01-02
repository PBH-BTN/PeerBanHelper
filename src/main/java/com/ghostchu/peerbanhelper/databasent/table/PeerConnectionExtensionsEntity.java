package com.ghostchu.peerbanhelper.databasent.table;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import org.jetbrains.annotations.NotNull;

import java.io.Serial;
import java.io.Serializable;
import java.time.OffsetDateTime;

@EqualsAndHashCode
@AllArgsConstructor
@NoArgsConstructor
@Data
@Accessors(chain = true)
@TableName(value = "peer_connection_extensions", autoResultMap = true)
public final class PeerConnectionExtensionsEntity implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField(value = "timeframe_at")
    private OffsetDateTime timeframeAt;
    @TableField(value = "downloader")
    private String downloader;
    @TableField(value = "extension")
    private String extension;
    @TableField(value = "counter")
    private long supportCounter;

    public void merge(@NotNull PeerConnectionExtensionsEntity appender) {
        this.supportCounter += appender.supportCounter;
    }
}
