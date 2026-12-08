package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.downloader.DownloaderLastStatus;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import com.google.gson.JsonObject;

public record DownloaderStatusDTO(
        @ApiField(value = "Last recorded status of the downloader", required = true) DownloaderLastStatus lastStatus,
        @ApiField(value = "Localized message for the last status", required = true) String lastStatusMessage,
        @ApiField(value = "Number of distinct torrent hashes in the current live peer snapshot for this downloader", required = true) long activeTorrents,
        @ApiField(value = "Number of peers in the current live peer snapshot for this downloader", required = true) long activePeers,
        @ApiField(value = "Downloader settings keyed by type. Demo mode redacts endpoint, username, password, and any HTTP Basic credentials", required = true) JsonObject config,
        @ApiField(value = "Whether PeerBanHelper monitoring is paused for this downloader", required = true) boolean paused) {
}
