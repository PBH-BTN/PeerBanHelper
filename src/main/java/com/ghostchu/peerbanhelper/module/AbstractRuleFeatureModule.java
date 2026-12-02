package com.ghostchu.peerbanhelper.module;

import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.rule.ModuleMatchCache;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public abstract class AbstractRuleFeatureModule extends AbstractFeatureModule implements RuleFeatureModule {
    private static final TranslationComponent N_A = new TranslationComponent("N/A");
    public static final CheckResult TEAPOT_CHECK_RESULT = new CheckResult(AbstractRuleFeatureModule.class, PeerAction.NO_ACTION, 0, N_A, new TranslationComponent("I'm a teapot"), StructuredData.create().add("status", "teapot"));
    public static final CheckResult OK_CHECK_RESULT = new CheckResult(AbstractRuleFeatureModule.class, PeerAction.NO_ACTION, 0, N_A, new TranslationComponent("Check passed"), StructuredData.create().add("status", "pass"));
    public static final CheckResult HANDSHAKING_CHECK_RESULT = new CheckResult(AbstractRuleFeatureModule.class, PeerAction.NO_ACTION, 0, N_A, new TranslationComponent("Peer handshaking"), StructuredData.create().add("status", "handshaking"));  @Getter
    private ModuleMatchCache cache;

    public boolean isHandShaking(Peer peer) {
        // 跳过此 Peer，速度都是0，可能是没有完成握手
        return peer.isHandshaking();
    }

    /**
     * 标记此模块不处理 Peer 封禁
     *
     * @return 占位 BanResult
     */
    @NotNull
    public CheckResult teapot() {
        return TEAPOT_CHECK_RESULT;
    }

    @Deprecated
    @NotNull
    public CheckResult pass() {
        return OK_CHECK_RESULT;
    }

    @NotNull
    public CheckResult pass(TranslationComponent reason, @NotNull StructuredData<String, Object> structuredData) {
        return new CheckResult(
                this.getClass(),
                PeerAction.NO_ACTION, 0,
                N_A,
                N_A,
                structuredData
        );
    }

    @NotNull
    public CheckResult handshaking() {
        return HANDSHAKING_CHECK_RESULT;
    }

}
