package com.ghostchu.peerbanhelper.platform.impl.webview;

import java.awt.Taskbar;
import java.awt.Toolkit;
import java.awt.event.FocusEvent;
import java.lang.foreign.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ghostchu.peerbanhelper.platform.impl.webview.NativeCalls.*;
import static java.lang.foreign.ValueLayout.*;

final class LinuxWebView extends NativeWebViewCanvas {
    private static final System.Logger LOG = System.getLogger(LinuxWebView.class.getName());

    static boolean availableOnDisplay() {
        if (!Toolkit.getDefaultToolkit().getClass().getName().equals("sun.awt.X11.XToolkit")) return false;
        // On XToolkit, successful Unity taskbar initialization starts the JDK's own gtk_main.
        // Leave that loop to AWT and use the external WebUI entry point in this session.
        if (Taskbar.isTaskbarSupported()) return false;
        try {
            var display = (MemorySegment) Gtk.invoke("gdk_display_get_default", PTR, types());
            return !Loop.INSTANCE.failed && Gtk.library.find("gtk_plug_new").isPresent() && (display.address() == 0 || Gtk.isX11(display));
        } catch (LinkageError e) {
            return false;
        }
    }

    private static final class Gtk {
        static final SymbolLookup library = SymbolLookup.libraryLookup("libgtk-3.so.0", Arena.global())
                .or(SymbolLookup.libraryLookup("libwebkit2gtk-4.1.so.0", Arena.global()))
                .or(SymbolLookup.libraryLookup("libglib-2.0.so.0", Arena.global()))
                .or(SymbolLookup.libraryLookup("libgobject-2.0.so.0", Arena.global()));
        static boolean isX11(MemorySegment display) {
            long type = (long) invoke("gdk_x11_display_get_type", JAVA_LONG, types());
            return (int) invoke("g_type_check_instance_is_a", JAVA_INT, types(ADDRESS, JAVA_LONG), display, type) != 0;
        }

        static Object invoke(String name, MemoryLayout result, MemoryLayout[] args, Object... values) {
            return call(symbol(library, name), result, args, values);
        }
    }

    // GTK owns one main context for all windows, including subsequent tray restores.
    private static final class Loop implements Runnable {
        static final Loop INSTANCE = new Loop();
        final ConcurrentLinkedQueue<Runnable> commands = new ConcurrentLinkedQueue<>();
        final MemorySegment drain = callback(this, "drain", FunctionDescriptor.of(JAVA_INT, ADDRESS), Arena.global());
        boolean started;
        volatile boolean ready;
        volatile boolean failed;

        synchronized void post(Runnable action) {
            if (failed) return;
            commands.add(action);
            if (!started) {
                started = true;
                Thread.ofPlatform().daemon().name("WebKitGTK").start(this);
            } else if (ready) {
                Gtk.invoke("g_idle_add", JAVA_INT, types(ADDRESS, ADDRESS), drain, NIL);
            }
        }

        int drain(MemorySegment ignored) {
            Runnable next;
            while ((next = commands.poll()) != null) {
                try { next.run(); }
                catch (Throwable e) { LOG.log(System.Logger.Level.WARNING, "WebKitGTK operation failed", e); }
            }
            return 0;
        }

        @Override
        public void run() {
            try (Arena arena = Arena.ofConfined()) {
                Gtk.invoke("gdk_set_allowed_backends", null, types(ADDRESS), arena.allocateFrom("x11"));
                if ((int) Gtk.invoke("gtk_init_check", JAVA_INT, types(ADDRESS, ADDRESS), NIL, NIL) == 0)
                    throw new IllegalStateException("GTK could not open the X11 display");
                MemorySegment display = (MemorySegment) Gtk.invoke("gdk_display_get_default", PTR, types());
                if (!Gtk.isX11(display))
                    throw new IllegalStateException("GTK is using a non-X11 display");
            } catch (Throwable e) {
                synchronized (this) {
                    failed = true;
                    commands.clear();
                }
                LOG.log(System.Logger.Level.WARNING, "Unable to initialize WebKitGTK", e);
                return;
            }
            synchronized (this) {
                ready = true;
                Gtk.invoke("g_idle_add", JAVA_INT, types(ADDRESS, ADDRESS), drain, NIL);
            }
            Gtk.invoke("gtk_main", null, types());
        }
    }

    private static final class NewWindow {
        static final MemorySegment CREATE = callback(new NewWindow(), "create",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS), Arena.global());

        MemorySegment create(MemorySegment source, MemorySegment action, MemorySegment data) {
            try {
                if ((int) Gtk.invoke("webkit_navigation_action_is_user_gesture", JAVA_INT, types(ADDRESS), action) != 0) {
                    var request = (MemorySegment) Gtk.invoke("webkit_navigation_action_get_request", PTR, types(ADDRESS), action);
                    var uri = (MemorySegment) Gtk.invoke("webkit_uri_request_get_uri", PTR, types(ADDRESS), request);
                    if (uri.address() != 0 && isWebLink(uri.getString(0))) {
                        int opened = (int) Gtk.invoke("gtk_show_uri_on_window", JAVA_INT,
                                types(ADDRESS, ADDRESS, JAVA_INT, ADDRESS), NIL, uri, 0, NIL);
                        if (opened == 0) LOG.log(System.Logger.Level.WARNING, "Unable to open WebUI link");
                    }
                }
            } catch (Throwable e) {
                LOG.log(System.Logger.Level.WARNING, "Unable to open WebUI link", e);
            }
            return NIL;
        }
    }

    private MemorySegment plug = NIL;
    private MemorySegment web = NIL;
    private View applied;
    private final AtomicBoolean updateQueued = new AtomicBoolean();

    LinuxWebView(boolean dark, String url) { super(dark, url); }

    @Override public void addNotify() {
        // XToolkit reads this setting inside createCanvas. Restore it before another Swing component is realized.
        String old = System.setProperty("sun.awt.xembedserver", "true");
        try {
            super.addNotify();
        } finally {
            if (old == null) System.clearProperty("sun.awt.xembedserver");
            else System.setProperty("sun.awt.xembedserver", old);
        }
    }

    @Override public boolean isTerminated() {
        return super.isTerminated() || Loop.INSTANCE.failed;
    }

    @Override void start() {
        long xid = (long) peerMethod(peer(this), "sun.awt.X11.XBaseWindow", "getWindow");
        Loop loop = Loop.INSTANCE;
        loop.post(() -> {
            if (removed) return;
            plug = (MemorySegment) Gtk.invoke("gtk_plug_new", PTR, types(JAVA_LONG), xid);
            Gtk.invoke("g_object_ref", PTR, types(ADDRESS), plug);
            // Release our context on the GTK thread. The default singleton is destroyed by libc on the JVM exit thread.
            var context = (MemorySegment) Gtk.invoke("webkit_web_context_new", PTR, types());
            web = (MemorySegment) Gtk.invoke("webkit_web_view_new_with_context", PTR, types(ADDRESS), context);
            Gtk.invoke("g_object_unref", null, types(ADDRESS), context);
            try (Arena arena = Arena.ofConfined()) {
                Gtk.invoke("g_signal_connect_data", JAVA_LONG, types(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT),
                        web, arena.allocateFrom("create"), NewWindow.CREATE, NIL, NIL, 0);
            }
            Gtk.invoke("gtk_container_add", null, types(ADDRESS, ADDRESS), plug, web);
            Gtk.invoke("gtk_widget_show", null, types(ADDRESS), web);
            apply();
        });
    }

    @Override void refresh() {
        if (updateQueued.compareAndSet(false, true)) {
            Loop.INSTANCE.post(() -> {
                updateQueued.set(false);
                apply();
            });
        }
    }

    private void apply() {
        if (plug.address() == 0) return;
        if (removed) {
            Gtk.invoke("gtk_widget_destroy", null, types(ADDRESS), plug);
            Gtk.invoke("g_object_unref", null, types(ADDRESS), plug);
            plug = web = NIL;
            terminated = true;
            return;
        }
        View target = view;
        try (Arena arena = Arena.ofConfined()) {
            if (applied == null || applied.dark() != target.dark()) {
                var settings = (MemorySegment) Gtk.invoke("gtk_settings_get_default", PTR, types());
                var value = arena.allocate(24, 8); // GValue on both 64-bit GLib ABIs
                Gtk.invoke("g_value_init", PTR, types(ADDRESS, JAVA_LONG), value, 5L << 2); // G_TYPE_BOOLEAN
                Gtk.invoke("g_value_set_boolean", null, types(ADDRESS, JAVA_INT), value, target.dark() ? 1 : 0);
                Gtk.invoke("g_object_set_property", null, types(ADDRESS, ADDRESS, ADDRESS),
                        settings, arena.allocateFrom("gtk-application-prefer-dark-theme"), value);
                Gtk.invoke("g_value_unset", null, types(ADDRESS), value);
            }
            if (applied == null || !applied.bounds().getSize().equals(target.bounds().getSize())) {
                Gtk.invoke("gtk_window_resize", null, types(ADDRESS, JAVA_INT, JAVA_INT), plug,
                        Math.max(1, target.bounds().width), Math.max(1, target.bounds().height));
            }
            if (applied == null || applied.visible() != target.visible()) {
                Gtk.invoke(target.visible() ? "gtk_widget_show" : "gtk_widget_hide", null, types(ADDRESS), plug);
            }
            if (applied == null || !target.url().equals(applied.url())) {
                Gtk.invoke("webkit_web_view_load_uri", null, types(ADDRESS, ADDRESS), web, arena.allocateFrom(target.url()));
            }
        }
        applied = target;
    }

    @Override void focusBrowser(FocusEvent.Cause cause) {
        Loop.INSTANCE.post(() -> {
            if (!removed && web.address() != 0) Gtk.invoke("gtk_widget_grab_focus", null, types(ADDRESS), web);
        });
    }
}
