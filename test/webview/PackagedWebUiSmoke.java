import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.MainJumpLoader;
import com.ghostchu.peerbanhelper.gui.impl.swing.mainwindow.SwingMainWindow;

import javax.swing.SwingUtilities;
import java.awt.Window;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Color;
import java.awt.Component;
import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class PackagedWebUiSmoke {
    private static SwingMainWindow desktop;

    private static void verifySystemTheme(boolean dark) throws Exception {
        String os = System.getProperty("os.name");
        String[] command;
        if (os.startsWith("Windows")) {
            command = new String[]{"reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                    "/v", "AppsUseLightTheme", "/t", "REG_DWORD", "/d", dark ? "0" : "1", "/f"};
        } else if (os.startsWith("Mac")) {
            command = dark ? new String[]{"defaults", "write", "-g", "AppleInterfaceStyle", "-string", "Dark"}
                    : new String[]{"defaults", "delete", "-g", "AppleInterfaceStyle"};
        } else {
            command = new String[]{"gsettings", "set", "org.gnome.desktop.interface", "color-scheme", dark ? "prefer-dark" : "prefer-light"};
        }
        if (new ProcessBuilder(command).start().waitFor() != 0) throw new AssertionError("System theme change failed");
        Robot robot = new Robot();
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        boolean[] matched = new boolean[1];
        Rectangle[] area = new Rectangle[1];
        while (System.nanoTime() < deadline) {
            SwingUtilities.invokeAndWait(() -> {
                matched[0] = desktop.getSwingGUI().isDarkMode() == dark;
                Component tab = desktop.getTabbedPane().getSelectedComponent();
                area[0] = new Rectangle(tab.getLocationOnScreen(), tab.getSize());
            });
            if (matched[0]) {
                var image = robot.createScreenCapture(area[0]);
                int matching = 0, total = 0;
                for (int y = 20; y < image.getHeight(); y += 24) {
                    for (int x = 20; x < image.getWidth(); x += 24) {
                        Color c = new Color(image.getRGB(x, y));
                        int brightness = (c.getRed() + c.getGreen() + c.getBlue()) / 3;
                        if (dark ? brightness < 90 : brightness > 180) matching++;
                        total++;
                    }
                }
                if (matching > total * 0.65) {
                    System.out.println("PASS desktop preference, Swing and rendered dashboard " + (dark ? "dark" : "light"));
                    return;
                }
            }
            Thread.sleep(300);
        }
        throw new AssertionError("Rendered dashboard did not follow the desktop preference; Swing matched: " + matched[0]);
    }

    public static void main(String[] args) throws Exception {
        var data = Files.createTempDirectory("pbh-webui-acceptance-");
        System.setProperty("pbh.datadir", data.toString());
        System.setProperty("pbh.serverAddress", "127.0.0.1");
        System.setProperty("pbh.port", "0");
        System.setProperty("pbh.apiToken", UUID.randomUUID().toString());
        System.setProperty("org.eclipse.swt.browser.EdgeDataDir", data.resolve("browser").toString());
        AtomicReference<Throwable> startupFailure = new AtomicReference<>();
        Thread.ofPlatform().name("PBH acceptance startup").start(() -> {
            try { MainJumpLoader.main(new String[]{"silent"}); }
            catch (Throwable e) { startupFailure.set(e); }
        });
        int code = 1;
        try {
            long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
            while (Main.getWebContainer() == null || !Main.getWebContainer().isStarted() || Main.getServer() == null) {
                if (startupFailure.get() != null) throw new AssertionError("PBH startup failed", startupFailure.get());
                if (System.nanoTime() > deadline) throw new AssertionError("PBH did not start");
                Thread.sleep(100);
            }
            CountDownLatch assets = new CountDownLatch(1), dashboard = new CountDownLatch(1);
            var jetty = Main.getWebContainer().getJavalin().jettyServer().server();
            jetty.setRequestLog((req, resp) -> {
                String path = req.getHttpURI().getPath();
                if (resp.getStatus() != 200) return;
                if (path.endsWith(".js")) assets.countDown();
                if (path.equals("/api/downloaders")) dashboard.countDown();
            });
            SwingUtilities.invokeAndWait(() -> {
                for (Window window : Window.getWindows()) {
                    if (window instanceof SwingMainWindow main) {
                        if (main.getTabbedPane().getTabCount() != 2) throw new AssertionError("WebUI tab is missing");
                        desktop = main;
                        main.setAlwaysOnTop(true);
                        main.setVisible(true);
                        main.getTabbedPane().setSelectedIndex(1);
                        return;
                    }
                }
                throw new AssertionError("PBH GUI did not create a main window");
            });
            if (!assets.await(60, TimeUnit.SECONDS)) throw new AssertionError("Embedded browser did not load packaged JavaScript");
            if (!dashboard.await(60, TimeUnit.SECONDS)) throw new AssertionError("Dashboard did not complete authenticated GET /api/downloaders");
            System.out.println("PASS bundled WebUI JavaScript and authenticated dashboard in the PBH Swing tab");
            if ("1".equals(System.getenv("PBH_TEST_SYSTEM_THEME"))) {
                verifySystemTheme(true);
                verifySystemTheme(false);
            }
            code = 0;
        } catch (Throwable e) {
            e.printStackTrace();
        } finally {
            SwingUtilities.invokeAndWait(() -> {
                for (Window window : Window.getWindows()) if (window instanceof SwingMainWindow) window.dispose();
            });
            System.exit(code);
        }
    }
}
