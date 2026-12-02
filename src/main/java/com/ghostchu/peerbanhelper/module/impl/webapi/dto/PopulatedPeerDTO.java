package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import kotlin.TuplesKt;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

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
                                 TranslationComponent rule, TranslationComponent reason,
                                 String structuredData) {
        public CheckResultDTO(CheckResult result) {
            this(result.moduleContext().getName(), result.action(), result.duration(),
                    result.rule(), result.reason(), JsonUtil.getGson().toJson(result)); // 传递字符串，而不是 JSON 对象
        }
    }
}
