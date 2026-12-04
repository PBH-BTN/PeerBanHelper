package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@AllArgsConstructor
@NoArgsConstructor
@Data
public final class QBittorrentBasicAuth {
    @ApiField(value = "HTTP Basic authentication username for the reverse proxy", nullable = true)
    private String user;
    @ApiField(value = "HTTP Basic authentication password for the reverse proxy", nullable = true)
    private String pass;
}
