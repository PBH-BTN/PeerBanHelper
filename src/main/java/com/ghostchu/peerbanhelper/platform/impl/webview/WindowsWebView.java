package com.ghostchu.peerbanhelper.platform.impl.webview;

import java.awt.event.FocusEvent;
import java.lang.foreign.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ghostchu.peerbanhelper.platform.impl.webview.NativeCalls.*;
import static java.lang.foreign.ValueLayout.*;

final class WindowsWebView extends NativeWebViewCanvas {
    private static final System.Logger LOG = System.getLogger(WindowsWebView.class.getName());
    private static final int WAKE = 0x8001;
    private static final StructLayout RECT = MemoryLayout.structLayout(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
    private static final String UNKNOWN = "00000000-0000-0000-c000-000000000046";
    private static final String PROFILE_VIEW = "f75f09a8-667e-4983-88d6-c8773f315e84";
    private static final String ENV_DONE = "4e8a3389-c9d8-4bd2-b6b5-124fee6cc14d";
    private static final String CTRL_DONE = "6c4819f3-c9b7-4260-8127-c9f5bde7f68c";
    private static final String MOVE_FOCUS = "69035451-6dc7-4cb8-9bce-b2bd70ad289f";

    static Path loader() {
        String arch = java.util.Set.of("aarch64", "arm64").contains(System.getProperty("os.arch")) ? "arm64" : "x64";
        try {
            Path location = Path.of(WindowsWebView.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (java.nio.file.Files.isDirectory(location)) {
                return Path.of("platform-natives", "windows-" + (arch.equals("x64") ? "x86_64" : "aarch64"),
                        "libraries", "webview2", arch, "WebView2Loader.dll").toAbsolutePath();
            }
            return location.getParent().resolve("libraries/webview2").resolve(arch).resolve("WebView2Loader.dll");
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean availableOnSystem() {
        if (!java.nio.file.Files.isRegularFile(loader())) return false;
        try (Arena temp = Arena.ofConfined()) {
            var out = temp.allocate(ADDRESS);
            int result = (int) Win.api("GetAvailableCoreWebView2BrowserVersionString", JAVA_INT, types(ADDRESS, ADDRESS), NIL, out);
            if (result < 0) return false;
            Win.api("CoTaskMemFree", null, types(ADDRESS), out.get(PTR, 0));
            return true;
        } catch (LinkageError e) {
            return false;
        }
    }

    private static final class Win {
        static final SymbolLookup libs = SymbolLookup.libraryLookup("user32", Arena.global())
                .or(SymbolLookup.libraryLookup("kernel32", Arena.global()))
                .or(SymbolLookup.libraryLookup("ole32", Arena.global()))
                .or(SymbolLookup.libraryLookup(loader(), Arena.global()));
        static Object api(String name, MemoryLayout result, MemoryLayout[] args, Object... values) {
            return call(symbol(libs, name), result, args, values);
        }
    }

    private static Object com(MemorySegment object, int slot, MemoryLayout result, MemoryLayout[] args, Object... values) {
        return call(object.get(PTR, 0).getAtIndex(PTR, slot), result, args, values);
    }

    private static int hr(MemorySegment object, int slot, MemoryLayout[] args, Object... values) {
        int code = (int) com(object, slot, JAVA_INT, args, values);
        check(code);
        return code;
    }

    private static void check(int code) {
        if (code < 0) throw new IllegalStateException("WebView2 HRESULT 0x" + Integer.toHexString(code));
    }

    private static MemorySegment wide(Arena arena, String text) {
        return arena.allocateFrom(text, StandardCharsets.UTF_16LE);
    }

    private static void release(MemorySegment object) {
        if (object.address() != 0) com(object, 2, JAVA_INT, types(ADDRESS), object);
    }

    private static MemorySegment guid(Arena arena, String value) {
        UUID id = UUID.fromString(value);
        var data = arena.allocate(16, 4);
        long high = id.getMostSignificantBits();
        data.set(JAVA_INT, 0, (int)(high >>> 32));
        data.set(JAVA_SHORT, 4, (short)(high >>> 16));
        data.set(JAVA_SHORT, 6, (short)high);
        data.set(JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 8, id.getLeastSignificantBits());
        return data;
    }

    private volatile int threadId;
    private int awtThread;
    private final AtomicInteger focus = new AtomicInteger(-1);
    private final AtomicInteger handlers = new AtomicInteger();
    private Arena arena;
    private MemorySegment parent, host = NIL, controller = NIL, web = NIL, profile = NIL;
    private MemorySegment bounds;
    private boolean closing;
    private boolean focusRegistered;
    private long focusToken;
    private View applied;

    WindowsWebView(boolean dark, String url) { super(dark, url); }

    @Override void start() {
        parent = MemorySegment.ofAddress((long)peerMethod(peer(this), "sun.awt.windows.WComponentPeer", "getHWnd"));
        Thread.ofPlatform().daemon().name("WebView2-STA").start(this::run);
    }

    @Override void refresh() {
        int id = threadId;
        if (id != 0) Win.api("PostThreadMessageW", JAVA_INT, types(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG), id, WAKE, 0L, 0L);
    }

    @Override void focusBrowser(FocusEvent.Cause cause) {
        focus.set(switch (cause) {
            case TRAVERSAL_FORWARD -> 1;
            case TRAVERSAL_BACKWARD -> 2;
            default -> 0;
        });
        refresh();
    }

    private void run() {
        try (Arena lifetime = Arena.ofShared()) {
            arena = lifetime;
            check((int) Win.api("CoInitializeEx", JAVA_INT, types(ADDRESS, JAVA_INT), NIL, 2));
            try {
                bounds = arena.allocate(RECT);
                MemorySegment message = arena.allocate(48, 8);
                Win.api("PeekMessageW", JAVA_INT, types(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT), message, NIL, 0, 0, 0);
                threadId = (int) Win.api("GetCurrentThreadId", JAVA_INT, types());
                if (!removed) initialize();
                while (true) {
                    if (removed || closing) closeBrowser();
                    if (closing && handlers.get() == 0) break;
                    int status = (int) Win.api("GetMessageW", JAVA_INT, types(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT), message, NIL, 0, 0);
                    if (status <= 0) break;
                    if (message.get(JAVA_INT, 8) == WAKE) {
                        if (!removed && !closing) {
                            try {
                                apply();
                            } catch (RuntimeException e) {
                                closing = true;
                                if (!removed) LOG.log(System.Logger.Level.WARNING, "Unable to update WebView2", e);
                            }
                        }
                    } else {
                        Win.api("TranslateMessage", JAVA_INT, types(ADDRESS), message);
                        Win.api("DispatchMessageW", JAVA_LONG, types(ADDRESS), message);
                    }
                }
            } finally {
                closeBrowser();
                if (awtThread != 0) Win.api("AttachThreadInput", JAVA_INT, types(JAVA_INT, JAVA_INT, JAVA_INT), threadId, awtThread, 0);
                threadId = 0;
                Win.api("CoUninitialize", null, types());
            }
        } catch (Throwable e) {
            if (!removed) LOG.log(System.Logger.Level.WARNING, "Unable to run WebView2", e);
        } finally {
            terminated = true;
        }
    }

    private void initialize() {
        awtThread = (int) Win.api("GetWindowThreadProcessId", JAVA_INT, types(ADDRESS, ADDRESS), parent, NIL);
        // The child controller and AWT's host are owned by separate Win32 UI threads.
        Win.api("AttachThreadInput", JAVA_INT, types(JAVA_INT, JAVA_INT, JAVA_INT), threadId, awtThread, 1);
        host = (MemorySegment) Win.api("CreateWindowExW", PTR,
                types(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
                0, wide(arena, "STATIC"), NIL, 0x56000000, 0, 0, 1, 1, parent, NIL, NIL, NIL);
        if (host.address() == 0) throw new IllegalStateException("Unable to create WebView2 host window");
        String folder = System.getProperty("org.eclipse.swt.browser.EdgeDataDir");
        if (folder == null) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData == null || localAppData.isBlank()) {
                throw new IllegalStateException("Set org.eclipse.swt.browser.EdgeDataDir when LOCALAPPDATA is unavailable");
            }
            folder = Path.of(localAppData, "SWT").toString();
        }
        Handler done = new Handler(ENV_DONE);
        try {
            check((int) Win.api("CreateCoreWebView2EnvironmentWithOptions", JAVA_INT,
                    types(ADDRESS, ADDRESS, ADDRESS, ADDRESS), NIL, wide(arena, folder), NIL, done.self));
        } finally {
            done.drop(done.self);
        }
    }

    private final class Handler {
        final MemorySegment self = arena.allocate(ADDRESS);
        final MemorySegment iid;
        final MemorySegment unknown = guid(arena, UNKNOWN);
        final String type;
        final AtomicInteger count = new AtomicInteger(1);

        Handler(String type) {
            this.type = type;
            iid = guid(arena, type);
            var table = arena.allocate(ADDRESS, 4);
            table.setAtIndex(ADDRESS, 0, callback(this, "query", FunctionDescriptor.of(JAVA_INT, ADDRESS, PTR, PTR), arena));
            table.setAtIndex(ADDRESS, 1, callback(this, "add", FunctionDescriptor.of(JAVA_INT, ADDRESS), arena));
            table.setAtIndex(ADDRESS, 2, callback(this, "drop", FunctionDescriptor.of(JAVA_INT, ADDRESS), arena));
            boolean event = type.equals(MOVE_FOCUS);
            table.setAtIndex(ADDRESS, 3, callback(this, event ? "moveFocus" : "complete",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, event ? PTR : JAVA_INT, PTR), arena));
            self.set(ADDRESS, 0, table);
            handlers.incrementAndGet();
        }

        int query(MemorySegment ignored, MemorySegment requested, MemorySegment out) {
            var value = requested.asSlice(0, 16);
            if (value.mismatch(iid) == -1 || value.mismatch(unknown) == -1) {
                out.set(ADDRESS, 0, self);
                add(self);
                return 0;
            }
            out.set(ADDRESS, 0, NIL);
            return 0x80004002;
        }

        int add(MemorySegment ignored) { return count.incrementAndGet(); }
        int drop(MemorySegment ignored) {
            int remaining = count.decrementAndGet();
            if (remaining == 0) {
                handlers.decrementAndGet();
                refresh();
            }
            return remaining;
        }

        int complete(MemorySegment ignored, int result, MemorySegment object) {
            try {
                if (removed || closing) return 0;
                check(result);
                if (type.equals(ENV_DONE)) {
                    var done = new Handler(CTRL_DONE);
                    try { hr(object, 3, types(ADDRESS, ADDRESS, ADDRESS), object, host, done.self); }
                    finally { done.drop(done.self); }
                } else {
                    attach(object);
                }
            } catch (Throwable e) {
                closing = true;
                LOG.log(System.Logger.Level.WARNING, "Unable to initialize WebView2", e);
                refresh();
            }
            return 0;
        }

        int moveFocus(MemorySegment ignored, MemorySegment sender, MemorySegment args) {
            try (Arena call = Arena.ofConfined()) {
                var reason = call.allocate(JAVA_INT);
                hr(args, 3, types(ADDRESS, ADDRESS), args, reason);
                hr(args, 5, types(ADDRESS, JAVA_INT), args, 1);
                traverse(reason.get(JAVA_INT, 0) == 2);
                return 0;
            } catch (Throwable e) {
                LOG.log(System.Logger.Level.WARNING, "WebView2 focus transfer failed", e);
                return 0x80004005;
            }
        }
    }

    private void attach(MemorySegment object) {
        // Borrowed completion result; acquire a reference for the lifetime of the Canvas.
        com(object, 1, JAVA_INT, types(ADDRESS), object);
        controller = object;
        var out = arena.allocate(ADDRESS);
        hr(controller, 25, types(ADDRESS, ADDRESS), controller, out);
        web = out.get(PTR, 0);
        int result = (int) com(web, 0, JAVA_INT, types(ADDRESS, ADDRESS, ADDRESS), web, guid(arena, PROFILE_VIEW), out);
        if (result == 0) {
            var view13 = out.get(PTR, 0);
            try {
                hr(view13, 105, types(ADDRESS, ADDRESS), view13, out);
                profile = out.get(PTR, 0);
            } finally { release(view13); }
        }
        var listener = new Handler(MOVE_FOCUS);
        try {
            hr(controller, 13, types(ADDRESS, ADDRESS, ADDRESS), controller, listener.self, out);
            focusToken = out.get(JAVA_LONG, 0);
            focusRegistered = true;
        } finally { listener.drop(listener.self); }
        apply();
    }

    private void apply() {
        if (controller.address() == 0 || removed || closing) return;
        View target = view;
        try (Arena call = Arena.ofConfined()) {
            if (applied == null || !applied.bounds().equals(target.bounds()) || !applied.windowSize().equals(target.windowSize()) ||
                    applied.visible() != target.visible()) {
                Win.api("GetClientRect", JAVA_INT, types(ADDRESS, ADDRESS), parent, bounds);
                Win.api("SetWindowPos", JAVA_INT, types(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
                        host, NIL, 0, 0, bounds.get(JAVA_INT, 8), bounds.get(JAVA_INT, 12), 0x14);
                hr(controller, 6, types(ADDRESS, RECT), controller, bounds);
                hr(controller, 23, types(ADDRESS), controller);
                if (!target.visible() && applied != null && applied.visible()) returnFocusToSwing();
                hr(controller, 4, types(ADDRESS, JAVA_INT), controller, target.visible() ? 1 : 0);
            }
            if (profile.address() != 0 && (applied == null || applied.dark() != target.dark()))
                hr(profile, 9, types(ADDRESS, JAVA_INT), profile, target.dark() ? 2 : 1);
            if (applied == null || !target.url().equals(applied.url()))
                hr(web, 5, types(ADDRESS, ADDRESS), web, wide(call, target.url()));
            int reason = focus.getAndSet(-1);
            if (reason >= 0 && target.visible()) hr(controller, 12, types(ADDRESS, JAVA_INT), controller, reason);
        }
        applied = target;
    }

    private void returnFocusToSwing() {
        var root = (MemorySegment) Win.api("GetAncestor", PTR, types(ADDRESS, JAVA_INT), parent, 2);
        var foreground = (MemorySegment) Win.api("GetForegroundWindow", PTR, types());
        if (root.address() != 0 && foreground.address() == root.address())
            Win.api("SetFocus", PTR, types(ADDRESS), root);
    }

    private void closeBrowser() {
        closing = true;
        if (controller.address() != 0) {
            if (focusRegistered) com(controller, 14, JAVA_INT, types(ADDRESS, JAVA_LONG), controller, focusToken);
            com(controller, 24, JAVA_INT, types(ADDRESS), controller);
            release(profile); release(web); release(controller);
            profile = web = controller = NIL;
        }
        if (host.address() != 0) {
            Win.api("DestroyWindow", JAVA_INT, types(ADDRESS), host);
            host = NIL;
        }
    }
}
