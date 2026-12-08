package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

/**
 * Peer DTO 对象，填充了额外的信息
 */
@AllArgsConstructor
@Data
public final class PopulatedPeerDTO {
    @ApiField("Downloader peer snapshot")
    private PeerWrapper peer;
    @ApiField(value = "Geolocation of the peer address, if available", nullable = true)
    private IPGeoData geo;
    @ApiField(value = "Reverse DNS name, if lookup is enabled and a record is available", nullable = true)
    private String ptrRecord;
    @ApiField("Results returned by the rules that checked this peer in the scan")
    private List<CheckResultDTO> checkResults;

    public record CheckResultDTO(
            @ApiField("Fully qualified class name of the checking module") String moduleContext,
            @ApiField("Action proposed by this rule") PeerAction action,
            @ApiField("Ban duration requested by the rule in milliseconds; a non-positive value uses the default if banned") long duration,
            @ApiField("Rule text translated for the request locale") String rule,
            @ApiField("Reason translated for the request locale") String reason,
            @ApiField("Rule-specific diagnostic JSON with dynamic keys and values") StructuredData<String, Object> structuredData) {
        public CheckResultDTO(CheckResult result, String locale) {
            this(result.moduleContext().getName(), result.action(), result.duration(),
                    tl(locale, result.rule()), tl(locale, result.reason()), result.structuredData());
        }
    }
}
