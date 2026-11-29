package com.ghostchu.peerbanhelper.downloader;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;

public record DownloaderBasicInfo(
        @ApiField(value = "Downloader ID, or null if no ID is available", required = true, nullable = true)
        String id,
        @ApiField(value = "Configured downloader name, or Unknown if the name or downloader is unavailable", required = true)
        String name,
        @ApiField(value = "Downloader adapter type, such as qBittorrent, or Unknown if the downloader is unavailable", required = true)
        String type
) {
}
