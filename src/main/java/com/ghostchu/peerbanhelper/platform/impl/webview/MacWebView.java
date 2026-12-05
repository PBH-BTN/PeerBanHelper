package com.ghostchu.peerbanhelper.platform.impl.webview;

import javax.swing.SwingUtilities;
import java.awt.event.FocusEvent;
import java.lang.foreign.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static com.ghostchu.peerbanhelper.platform.impl.webview.NativeCalls.*;
import static java.lang.foreign.ValueLayout.*;

final class MacWebView extends NativeWebViewCanvas {
    private static final System.Logger LOG = System.getLogger(MacWebView.class.getName());
    private static final SymbolLookup OBJC = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());
    private static final SymbolLookup SYSTEM = SymbolLookup.libraryLookup("/usr/lib/libSystem.B.dylib", Arena.global());
    private static final SymbolLookup APPKIT = SymbolLookup.libraryLookup(
            "/System/Library/Frameworks/AppKit.framework/AppKit", Arena.global());
    private static final SymbolLookup WEBKIT = SymbolLookup.libraryLookup(
            "/System/Library/Frameworks/WebKit.framework/WebKit", Arena.global());
    private static final MemorySegment SEND = symbol(OBJC, "objc_msgSend");
    private static final StructLayout RECT = MemoryLayout.structLayout(JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE);
    private static final ConcurrentHashMap<String, MemorySegment> selectors = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Runnable> work = new ConcurrentHashMap<>();
    private static final AtomicLong id = new AtomicLong();
    private static final MemorySegment RUN = callback(new MainQueue(), "run", FunctionDescriptor.ofVoid(ADDRESS), Arena.global());

    private static final class MainQueue {
        void run(MemorySegment context) {
            try {
                work.remove(context.address()).run();
            } catch (Throwable e) {
                LOG.log(System.Logger.Level.ERROR, "WKWebView operation failed", e);
            }
        }
    }

    private static void dispatch(Runnable action) {
        long job = id.incrementAndGet();
        work.put(job, action);
        call(symbol(SYSTEM, "dispatch_async_f"), null, types(ADDRESS, ADDRESS, ADDRESS),
                symbol(SYSTEM, "_dispatch_main_q"), MemorySegment.ofAddress(job), RUN);
    }

    private static MemorySegment selector(String name) {
        return selectors.computeIfAbsent(name, key -> {
            try (Arena arena = Arena.ofConfined()) {
                return (MemorySegment) call(symbol(OBJC, "sel_registerName"), PTR, types(ADDRESS), arena.allocateFrom(key));
            }
        });
    }

    private static MemorySegment object(MemorySegment receiver, String method) {
        return (MemorySegment) call(SEND, PTR, types(ADDRESS, ADDRESS), receiver, selector(method));
    }

    private static MemorySegment object(MemorySegment receiver, String method, MemorySegment value) {
        return (MemorySegment) call(SEND, PTR, types(ADDRESS, ADDRESS, ADDRESS), receiver, selector(method), value);
    }

    private static void set(MemorySegment receiver, String method, MemorySegment value) {
        call(SEND, null, types(ADDRESS, ADDRESS, ADDRESS), receiver, selector(method), value);
    }

    private static MemorySegment cls(String name, Arena arena) {
        return (MemorySegment) call(symbol(OBJC, "objc_getClass"), PTR, types(ADDRESS), arena.allocateFrom(name));
    }

    private static MemorySegment rect(Arena arena, double x, double y, double width, double height) {
        var r = arena.allocate(RECT);
        r.set(JAVA_DOUBLE, 0, x);
        r.set(JAVA_DOUBLE, 8, y);
        r.set(JAVA_DOUBLE, 16, width);
        r.set(JAVA_DOUBLE, 24, height);
        return r;
    }

    // WKWebView keeps a weak UI delegate. All views share this process-lifetime, stateless delegate.
    private static final class NewWindowDelegate {
        static final MemorySegment INSTANCE = register();

        private static MemorySegment register() {
            try (Arena arena = Arena.ofConfined()) {
                var delegateClass = (MemorySegment) call(symbol(OBJC, "objc_allocateClassPair"), PTR,
                        types(ADDRESS, ADDRESS, JAVA_LONG), cls("NSObject", arena), arena.allocateFrom("PBHWebViewUIDelegate"), 0L);
                if (delegateClass.address() == 0) throw new IllegalStateException("Unable to allocate WKWebView UI delegate");
                var method = selector("webView:createWebViewWithConfiguration:forNavigationAction:windowFeatures:");
                var impl = callback(new NewWindowDelegate(), "create",
                        FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS), Arena.global());
                byte added = (byte) call(symbol(OBJC, "class_addMethod"), JAVA_BYTE,
                        types(ADDRESS, ADDRESS, ADDRESS, ADDRESS), delegateClass, method, impl, arena.allocateFrom("@@:@@@@"));
                if (added == 0) {
                    call(symbol(OBJC, "objc_disposeClassPair"), null, types(ADDRESS), delegateClass);
                    throw new IllegalStateException("Unable to register WKWebView new-window handler");
                }
                call(symbol(OBJC, "objc_registerClassPair"), null, types(ADDRESS), delegateClass);
                return object(delegateClass, "new");
            }
        }

        MemorySegment create(MemorySegment self, MemorySegment cmd, MemorySegment source, MemorySegment configuration,
                             MemorySegment action, MemorySegment features) {
            try {
                long type = (long) call(SEND, JAVA_LONG, types(ADDRESS, ADDRESS), action, selector("navigationType"));
                if (type == 0) { // WKNavigationTypeLinkActivated
                    var url = object(object(action, "request"), "URL");
                    var text = object(object(url, "absoluteString"), "UTF8String");
                    if (text.address() != 0 && isWebLink(text.getString(0))) {
                        try (Arena arena = Arena.ofConfined()) {
                            var workspace = object(cls("NSWorkspace", arena), "sharedWorkspace");
                            byte opened = (byte) call(SEND, JAVA_BYTE, types(ADDRESS, ADDRESS, ADDRESS),
                                    workspace, selector("openURL:"), url);
                            if (opened == 0) LOG.log(System.Logger.Level.WARNING, "Unable to open WebUI link");
                        }
                    }
                }
            } catch (Throwable e) {
                LOG.log(System.Logger.Level.WARNING, "Unable to open WebUI link", e);
            }
            return NIL;
        }
    }

    private MemorySegment parent = NIL;
    private MemorySegment web = NIL;
    private View applied;
    private final AtomicBoolean pending = new AtomicBoolean();

    MacWebView(boolean dark, String url) { super(dark, url); }

    @Override void start() {
        Object window = peer(SwingUtilities.getWindowAncestor(this));
        Object platform = peerMethod(window, "sun.lwawt.LWWindowPeer", "getPlatformWindow");
        Object content = peerMethod(platform, "sun.lwawt.macosx.CPlatformWindow", "getContentView");
        long ptr = (long) peerMethod(content, "sun.lwawt.macosx.CPlatformView", "getAWTView");
        parent = MemorySegment.ofAddress(ptr);
        dispatch(() -> {
            if (removed) return;
            try (Arena arena = Arena.ofConfined()) {
                var config = object(cls("WKWebViewConfiguration", arena), "new");
                var allocated = object(cls("WKWebView", arena), "alloc");
                web = (MemorySegment) call(SEND, PTR, types(ADDRESS, ADDRESS, RECT, ADDRESS),
                        allocated, selector("initWithFrame:configuration:"), rect(arena, 0, 0, 1, 1), config);
                call(SEND, null, types(ADDRESS, ADDRESS), config, selector("release"));
                set(web, "setUIDelegate:", NewWindowDelegate.INSTANCE);
                set(parent, "addSubview:", web);
                apply();
            }
        });
    }

    @Override void refresh() {
        if (pending.compareAndSet(false, true)) dispatch(() -> {
            pending.set(false);
            apply();
        });
    }

    private void apply() {
        if (web.address() == 0) return;
        if (removed) {
            call(SEND, null, types(ADDRESS, ADDRESS), web, selector("removeFromSuperview"));
            call(SEND, null, types(ADDRESS, ADDRESS), web, selector("release"));
            web = NIL;
            terminated = true;
            return;
        }
        View target = view;
        try (Arena arena = Arena.ofConfined()) {
            if (applied == null || !target.bounds().equals(applied.bounds()) || !target.windowSize().equals(applied.windowSize())) {
                var b = target.bounds();
                boolean flipped = (byte) call(SEND, JAVA_BYTE, types(ADDRESS, ADDRESS), parent, selector("isFlipped")) != 0;
                double y = flipped ? b.y : target.windowSize().height - b.y - b.height;
                call(SEND, null, types(ADDRESS, ADDRESS, RECT), web, selector("setFrame:"), rect(arena, b.x, y, b.width, b.height));
            }
            if (applied == null || target.visible() != applied.visible())
                call(SEND, null, types(ADDRESS, ADDRESS, JAVA_BYTE), web, selector("setHidden:"), (byte)(target.visible() ? 0 : 1));
            if (applied == null || target.dark() != applied.dark()) {
                var name = symbol(APPKIT, target.dark() ? "NSAppearanceNameDarkAqua" : "NSAppearanceNameAqua")
                        .reinterpret(ADDRESS.byteSize()).get(PTR, 0);
                set(web, "setAppearance:", object(cls("NSAppearance", arena), "appearanceNamed:", name));
            }
            if (applied == null || !target.url().equals(applied.url())) {
                var string = object(cls("NSString", arena), "stringWithUTF8String:", arena.allocateFrom(target.url()));
                var url = object(cls("NSURL", arena), "URLWithString:", string);
                object(web, "loadRequest:", object(cls("NSURLRequest", arena), "requestWithURL:", url));
            }
        }
        applied = target;
    }

    @Override void focusBrowser(FocusEvent.Cause cause) {
        dispatch(() -> {
            if (!removed && web.address() != 0)
                call(SEND, JAVA_BYTE, types(ADDRESS, ADDRESS, ADDRESS), object(web, "window"), selector("makeFirstResponder:"), web);
        });
    }
}
