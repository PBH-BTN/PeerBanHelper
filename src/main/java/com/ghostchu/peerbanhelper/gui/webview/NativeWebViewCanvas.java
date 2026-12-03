package com.ghostchu.peerbanhelper.gui.webview;

import javax.swing.SwingUtilities;
import java.awt.Canvas;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.HierarchyBoundsAdapter;
import java.awt.event.HierarchyEvent;
import java.lang.reflect.Field;
import java.util.Locale;

public abstract class NativeWebViewCanvas extends Canvas {
    record View(Rectangle bounds, Dimension windowSize, boolean visible, boolean dark, String url) {}

    private boolean dark;
    private String url;
    volatile View view;
    volatile boolean removed;
    volatile boolean terminated;

    private static String platform() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT);
    }

    public static boolean available() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return false;
        String arch = System.getProperty("os.arch");
        if (!arch.equals("amd64") && !arch.equals("x86_64") && !arch.equals("aarch64") && !arch.equals("arm64")) return false;
        if (platform().startsWith("windows")) return WindowsWebView.availableOnSystem();
        if (platform().startsWith("mac")) return true;
        return platform().equals("linux") && LinuxWebView.availableOnDisplay();
    }

    public static NativeWebViewCanvas create(boolean dark, String url) {
        if (platform().startsWith("windows")) return new WindowsWebView(dark, url);
        if (platform().startsWith("mac")) return new MacWebView(dark, url);
        return new LinuxWebView(dark, url);
    }

    NativeWebViewCanvas(boolean dark, String url) {
        this.dark = dark;
        this.url = url;
        setFocusable(true);
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent event) { publish(); }
            @Override public void componentMoved(ComponentEvent event) { publish(); }
        });
        addHierarchyListener(event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) publish();
        });
        addHierarchyBoundsListener(new HierarchyBoundsAdapter() {
            @Override public void ancestorResized(HierarchyEvent event) { publish(); }
            @Override public void ancestorMoved(HierarchyEvent event) { publish(); }
        });
        addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent event) { focusBrowser(event.getCause()); }
        });
    }

    private void publish() {
        Window window = SwingUtilities.getWindowAncestor(this);
        if (window == null || !isDisplayable() || removed) return;
        Point origin = SwingUtilities.convertPoint(this, 0, 0, window);
        var insets = window.getInsets();
        origin.translate(-insets.left, -insets.top);
        view = new View(new Rectangle(origin, getSize()),
                new Dimension(window.getWidth() - insets.left - insets.right,
                        window.getHeight() - insets.top - insets.bottom), isShowing(), dark, url);
        if (started) refresh();
    }

    private boolean started;

    @Override public void addNotify() {
        super.addNotify();
        publish();
        start();
        started = true;
    }

    @Override public void removeNotify() {
        removed = true;
        if (started) refresh();
        super.removeNotify();
    }

    public void setUrl(String url) { this.url = url; publish(); }
    public void setDarkMode(boolean dark) { this.dark = dark; publish(); }
    public boolean isTerminated() { return terminated; }

    void traverse(boolean backward) {
        EventQueue.invokeLater(() -> {
            if (removed) return;
            if (backward) transferFocusBackward();
            else transferFocus();
        });
    }

    static Object peer(Component component) {
        try {
            Field field = Component.class.getDeclaredField("peer");
            field.setAccessible(true);
            return field.get(component);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static Object peerMethod(Object target, String owner, String name) {
        try {
            var method = Class.forName(owner).getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    abstract void start();
    abstract void refresh();
    abstract void focusBrowser(FocusEvent.Cause cause);
}
