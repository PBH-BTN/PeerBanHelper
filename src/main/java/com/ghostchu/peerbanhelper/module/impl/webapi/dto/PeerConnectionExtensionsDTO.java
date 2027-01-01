package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@AllArgsConstructor
@NoArgsConstructor
@Data
public class PeerConnectionExtensionsDTO {
    @ApiField(value = "Time bucket start timestamp in Unix epoch milliseconds", required = true)
    private long key;
    @ApiField(value = "Map of BitTorrent extension name to tracking record count (counted per downloader, torrent, and peer endpoint within the time bucket, not deduplicated by unique peer)", required = true)
    private Map<String, Long> extensions;
}
