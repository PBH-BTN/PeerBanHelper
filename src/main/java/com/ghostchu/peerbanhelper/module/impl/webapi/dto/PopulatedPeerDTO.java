package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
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
    private PeerWrapper peer;
    private IPGeoData geo;
    private String ptrRecord;
    private List<CheckResultDTO> checkResults;

    public record CheckResultDTO(String moduleContext, PeerAction action, long duration,
                                 String rule, String reason,
                                 StructuredData<String, Object> structuredData) {
        public CheckResultDTO(CheckResult result, String locale) {
            this(result.moduleContext().getName(), result.action(), result.duration(),
                    tl(locale, result.rule()), tl(locale, result.reason()), result.structuredData());
        }
    }
}
