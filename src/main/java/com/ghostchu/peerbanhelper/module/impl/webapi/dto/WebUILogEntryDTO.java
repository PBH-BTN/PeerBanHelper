package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;

@AllArgsConstructor
@Data
public final class WebUILogEntryDTO {
    @ApiField(value = "Log entry time in Unix epoch milliseconds", required = true)
    private long time;
    @ApiField(value = "Name of the thread that logged the entry", required = true)
    private String thread;
    @ApiField(value = "Log severity", required = true, values = {
            @ApiField.Value(value = "TRACE", description = "Fine-grained diagnostic details."),
            @ApiField.Value(value = "DEBUG", description = "Diagnostic information for troubleshooting."),
            @ApiField.Value(value = "INFO", description = "Normal application activity."),
            @ApiField.Value(value = "WARN", description = "An unexpected condition that may require attention."),
            @ApiField.Value(value = "ERROR", description = "An operation failed.")
    })
    private String level;
    @ApiField(value = "Formatted log message", required = true)
    private String content;
    @ApiField(value = "Process-local sequence number assigned to the entry", required = true)
    private long offset;
}
