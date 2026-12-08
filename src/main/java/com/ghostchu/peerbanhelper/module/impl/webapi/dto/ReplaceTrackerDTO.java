package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;

import java.util.List;

public record ReplaceTrackerDTO(
        @ApiField(value = "Case-sensitive text to find within tracker URLs", required = true, minLength = 1)
        String from,
        @ApiField(value = "Replacement text for each occurrence", required = true, minLength = 1)
        String to,
        @ApiField(value = "Downloader IDs to process. Omit, pass null, or use an empty list to process all downloaders", nullable = true)
        List<String> downloaders
) {
}
