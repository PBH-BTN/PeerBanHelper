import com.ghostchu.peerbanhelper.platform.impl.webview.WebViewFactories;
import com.ghostchu.peerbanhelper.platform.types.WebView;
import com.ghostchu.peerbanhelper.platform.types.WebViewFactory;
import com.sun.net.httpserver.HttpServer;

import javax.swing.*;
import java.awt.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

// Run on a graphical desktop. Each assertion observes a real browser or an AWT input event.
public class WebViewSmoke {
    static final String PAGE = """
            <!doctype html><meta charset=utf-8><style>input{width:95%;height:160px;background:#70b78c}</style><input id=field><input id=next>
            <script>
            const theme=matchMedia('(prefers-color-scheme: dark)');
            const id=Math.random();
            let seq=0;
            function report() {
              fetch('/state?'+[location.pathname,location.search.slice(1),id,++seq,theme.matches,innerWidth,field.value,next.value].join(',')).catch(()=>{});
            }
            theme.addEventListener('change',report);document.addEventListener('input',report);
            addEventListener('resize',report);addEventListener('load',report);
            </script>
            """;
    record State(String path, String id, int sequence, boolean dark, int width, String value, String second) {}
    static volatile State state;
    private static long generation;

    private static synchronized String nextUrl(String path) {
        return url + path + "?" + ++generation;
    }

    private static synchronized void report(long pageGeneration, State next) {
        if (pageGeneration == generation && (state == null || !state.id.equals(next.id) || next.sequence > state.sequence)) {
            state = next;
        }
    }
    static JFrame frame;
    static JTabbedPane tabs;
    static JPanel webPanel;
    static WebViewFactory factory;
    static WebView web;
    static JTextField other;
    static String url;
    static Robot robot;

    static void await(String step, BooleanSupplier predicate) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (!predicate.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError(step + " timed out, last page state " + state);
            Thread.sleep(100);
        }
        System.out.println("PASS " + step);
    }

    static void mount(boolean dark, String path) {
        web = factory.create(dark, nextUrl(path));
        webPanel.add(web.getComponent());
        webPanel.revalidate();
    }

    static void click(Component component, int y) throws Exception {
        Point[] point = new Point[1];
        SwingUtilities.invokeAndWait(() -> point[0] = component.getLocationOnScreen());
        if (component == webPanel) {
            await("browser painted at input coordinates", () -> {
                Color color = robot.getPixelColor(point[0].x + 50, point[0].y + y);
                return Math.abs(color.getRed() - 112) < 12 && Math.abs(color.getGreen() - 183) < 12 && Math.abs(color.getBlue() - 140) < 12;
            });
        }
        if (component == other) {
            await("Swing tab painted", () -> {
                Color color = robot.getPixelColor(point[0].x + 50, point[0].y + y);
                return Math.abs(color.getRed() - 230) < 12 && Math.abs(color.getGreen() - 200) < 12;
            });
        }
        robot.mouseMove(point[0].x + 50, point[0].y + y);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", request -> {
            try (request) {
                if (request.getRequestURI().getPath().equals("/state")) {
                    String[] v = request.getRequestURI().getQuery().split(",", -1);
                    State next = new State(v[0], v[2], Integer.parseInt(v[3]), Boolean.parseBoolean(v[4]), Integer.parseInt(v[5]), v[6], v[7]);
                    report(Long.parseLong(v[1]), next);
                    request.sendResponseHeaders(204, -1);
                } else {
                    byte[] body = PAGE.getBytes(StandardCharsets.UTF_8);
                    request.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                    request.getResponseHeaders().set("Cache-Control", "no-store");
                    request.sendResponseHeaders(200, body.length);
                    request.getResponseBody().write(body);
                }
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        int exit = 1;
        try {
            robot = new Robot();
            robot.setAutoDelay(80);
            SwingUtilities.invokeAndWait(() -> {
                factory = System.getProperty("os.name").startsWith("Windows")
                        ? WebViewFactories.forWindows() : WebViewFactories.forPosix();
                if (factory == null) throw new AssertionError("GUI backend unavailable");
                frame = new JFrame("PeerBanHelper WebView acceptance");
                tabs = new JTabbedPane();
                other = new JTextField();
                other.setBackground(new Color(230, 200, 170));
                webPanel = new JPanel(new BorderLayout());
                tabs.addTab("WebUI", webPanel);
                tabs.addTab("Logs", other);
                frame.add(tabs);
                frame.setAlwaysOnTop(true);
                frame.setSize(680, 440);
                frame.setLocation(70, 70);
                frame.setVisible(true);
                mount(false, "/startup");
                web.setUrl(nextUrl("/ready"));
            });
            await("navigate after service startup", () -> state != null && state.path.equals("/ready") && !state.dark && state.width > 100);
            String id = state.id;
            click(webPanel, 50);
            robot.keyPress(KeyEvent.VK_A);
            robot.keyRelease(KeyEvent.VK_A);
            await("keyboard input", () -> state.value.equals("a"));
            robot.keyPress(KeyEvent.VK_TAB);
            robot.keyRelease(KeyEvent.VK_TAB);
            robot.keyPress(KeyEvent.VK_D);
            robot.keyRelease(KeyEvent.VK_D);
            await("Tab and keyboard input in second field", () -> state.second.equals("d"));
            SwingUtilities.invokeAndWait(() -> web.setDarkMode(true));
            await("dark theme preserves input and document", () -> state.dark && state.value.equals("a") && state.id.equals(id));
            SwingUtilities.invokeAndWait(() -> web.setDarkMode(false));
            await("light theme", () -> !state.dark && state.id.equals(id));
            int width = state.width;
            SwingUtilities.invokeAndWait(() -> frame.setSize(830, 540));
            await("resize", () -> state.width > width + 50);
            SwingUtilities.invokeAndWait(() -> tabs.setSelectedIndex(1));
            click(other, Math.max(5, other.getHeight()/2));
            robot.keyPress(KeyEvent.VK_B);
            robot.keyRelease(KeyEvent.VK_B);
            await("hidden web view releases mouse and keyboard", () -> other.getText().equals("b"));
            SwingUtilities.invokeAndWait(() -> tabs.setSelectedIndex(0));
            click(webPanel, 50);
            robot.keyPress(KeyEvent.VK_C);
            robot.keyRelease(KeyEvent.VK_C);
            await("restore selected tab", () -> state.id.equals(id) && state.value.contains("c"));
            SwingUtilities.invokeAndWait(() -> {
                frame.setVisible(false);
                webPanel.remove(web.getComponent());
                frame.setVisible(true);
                mount(true, "/restored");
            });
            await("tray lifecycle", () -> state.path.equals("/restored") && state.dark && !state.id.equals(id));
            long restoredGeneration = generation;
            State restored = state;
            SwingUtilities.invokeAndWait(() -> {
                webPanel.remove(web.getComponent());
                mount(false, "/cancelled");
                webPanel.remove(web.getComponent());
                mount(false, "/final");
            });
            await("remove while initializing", () -> state.path.equals("/final") && !state.dark);
            report(restoredGeneration, restored);
            if (!state.path.equals("/final")) throw new AssertionError("A removed page replaced the current report");
            System.out.println("PASS stale report ignored");
            System.out.println("PASS " + System.getProperty("os.name") + " " + System.getProperty("os.arch") + " " + Runtime.version());
            exit = 0;
        } catch (Throwable failure) {
            failure.printStackTrace();
            if (frame != null && frame.isShowing()) {
                System.out.println("WebUI " + webPanel.getLocationOnScreen() + " " + webPanel.getSize()
                        + ", display " + Toolkit.getDefaultToolkit().getScreenSize()
                        + ", log input [" + other.getText() + "]");
                var file = new java.io.File("build/webview-test/failed-window.png");
                file.getParentFile().mkdirs();
                javax.imageio.ImageIO.write(robot.createScreenCapture(frame.getBounds()), "png", file);
            }
        } finally {
            SwingUtilities.invokeAndWait(() -> { if (frame != null) frame.dispose(); });
            server.stop(0);
            TimeUnit.MILLISECONDS.sleep(500);
            System.exit(exit);
        }
    }
}
