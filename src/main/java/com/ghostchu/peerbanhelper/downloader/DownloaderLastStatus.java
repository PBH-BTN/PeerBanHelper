package com.ghostchu.peerbanhelper.downloader;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;

public enum DownloaderLastStatus {
    @ApiField("The downloader passed its last login check")
    HEALTHY,
    @ApiField("PeerBanHelper monitoring is paused for this downloader")
    PAUSED,
    @ApiField("The downloader requires operator action")
    NEED_TAKE_ACTION,
    @ApiField("The last downloader check failed")
    ERROR,
    @ApiField("PeerBanHelper has yet to determine the downloader status")
    UNKNOWN
}
