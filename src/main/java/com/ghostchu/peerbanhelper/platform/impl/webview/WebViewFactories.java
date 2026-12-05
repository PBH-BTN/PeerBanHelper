package com.ghostchu.peerbanhelper.platform.impl.webview;

import com.ghostchu.peerbanhelper.platform.types.WebViewFactory;

import java.awt.GraphicsEnvironment;
import java.util.Locale;
import java.util.Set;

public final class WebViewFactories {
    private static final Set<String> ARCHITECTURES = Set.of("amd64", "x86_64", "aarch64", "arm64");

    private WebViewFactories() {}

    public static WebViewFactory forWindows() {
        if (!supportsDesktop() || !WindowsWebView.availableOnSystem()) return null;
        return WindowsWebView::new;
    }

    public static WebViewFactory forPosix() {
        if (!supportsDesktop()) return null;
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.startsWith("mac")) return MacWebView::new;
        if (os.equals("linux") && LinuxWebView.availableOnDisplay()) return LinuxWebView::new;
        return null;
    }

    private static boolean supportsDesktop() {
        return !GraphicsEnvironment.isHeadless() && ARCHITECTURES.contains(System.getProperty("os.arch"));
    }
}
