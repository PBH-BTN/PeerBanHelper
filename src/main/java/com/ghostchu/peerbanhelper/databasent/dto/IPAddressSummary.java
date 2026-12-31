package com.ghostchu.peerbanhelper.databasent.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class IPAddressSummary {
    private long recordCount;
    private long totalUploaded;
    private long totalDownloaded;
    private OffsetDateTime firstTimeSeen;
    private OffsetDateTime lastTimeSeen;
}
