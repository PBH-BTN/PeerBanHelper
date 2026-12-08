package com.ghostchu.peerbanhelper.platform.types;

@FunctionalInterface
public interface WebViewFactory {
    WebView create(boolean dark, String url);
}
