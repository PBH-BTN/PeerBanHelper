package com.ghostchu.peerbanhelper.platform;

import com.ghostchu.peerbanhelper.platform.types.EcoQosAPI;
import com.ghostchu.peerbanhelper.platform.types.MalwareScanner;
import com.ghostchu.peerbanhelper.platform.types.WebViewFactory;
import org.jetbrains.annotations.Nullable;

public interface Platform {
    default @Nullable WebViewFactory getWebViewFactory() {
        return null;
    }

    @Nullable EcoQosAPI getEcoQosAPI();

    @Nullable MalwareScanner getMalwareScanner();
}
