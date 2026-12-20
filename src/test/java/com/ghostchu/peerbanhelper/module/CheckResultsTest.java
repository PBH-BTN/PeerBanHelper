package com.ghostchu.peerbanhelper.module;

import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import org.junit.jupiter.api.Test;

import static com.ghostchu.peerbanhelper.module.PeerAction.*;
import static org.junit.jupiter.api.Assertions.assertSame;

class CheckResultsTest {
    private CheckResult result(PeerAction action, long duration) {
        var text = new TranslationComponent(action.name());
        return new CheckResult(getClass(), action, duration, text, text, StructuredData.create());
    }

    @Test
    void permissiveSkipOnlyCancelsPermissiveBan() {
        var skip = result(SKIP_PERMISSIVE, 0);
        var permissive = result(BAN_PERMISSIVE, 60000);
        var disconnect = result(BAN_FOR_DISCONNECT, 5000);
        var shorter = result(BAN_FOR_DISCONNECT, 1000);
        var ban = result(BAN, 60000);
        var enforce = result(SKIP_ENFORCE, 0);

        assertSame(skip, CheckResults.of(permissive, skip).worstest());
        assertSame(disconnect, CheckResults.of(disconnect, permissive).worstest());
        assertSame(disconnect, CheckResults.of(skip, disconnect).worstest());
        assertSame(disconnect, CheckResults.of(disconnect, permissive, skip, shorter).worstest());
        assertSame(disconnect, CheckResults.of(shorter, skip, permissive, disconnect).worstest());
        assertSame(ban, CheckResults.of(skip, disconnect, ban).worstest());
        assertSame(enforce, CheckResults.of(enforce, ban, skip, disconnect).worstest());
    }
}
