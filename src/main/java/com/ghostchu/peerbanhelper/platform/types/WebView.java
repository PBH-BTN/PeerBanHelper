package com.ghostchu.peerbanhelper.platform.types;

import java.awt.Component;

public interface WebView {
    Component getComponent();

    void setUrl(String url);

    void setDarkMode(boolean dark);

    boolean isTerminated();
}
