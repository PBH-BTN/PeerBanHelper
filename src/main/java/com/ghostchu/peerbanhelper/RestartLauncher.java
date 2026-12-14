package com.ghostchu.peerbanhelper;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class RestartLauncher {
    private static final int RESTART_EXIT_CODE = 42;

    private RestartLauncher() {
    }

    static void restart() throws IOException {
        var release = ExternalSwitch.parse("pbh.release", "");
        if ("install4j".equals(release)) {
            var launcher = Path.of(System.getProperty("exe4j.moduleName")).toAbsolutePath();
            if (Boolean.getBoolean("pbh.install4j.service")) {
                // The service manager owns both the stop and the subsequent start.
                var command = isWindows() ? "/restart" : "restart";
                var process = new ProcessBuilder(launcher.toString(), command).inheritIO().start();
                if (process.onExit().join().exitValue() != 0) {
                    throw new IOException("Service restart failed");
                }
                return;
            }
            var command = new ArrayList<String>();
            if (Files.isDirectory(launcher) && launcher.toString().endsWith(".app")) {
                command.addAll(List.of("/usr/bin/open", "-n", launcher.toString(), "--args"));
            } else if (Files.isExecutable(launcher)) {
                command.add(launcher.toString());
            } else {
                throw new IOException("Cannot execute launcher " + launcher);
            }
            // install4j supplies the fixed silent/nogui argument again on launch.
            var args = Arrays.asList(Main.getStartupArgs());
            if (!args.isEmpty() && List.of("silent", "nogui").contains(args.getFirst())) {
                args = args.subList(1, args.size());
            }
            command.addAll(args);
            launchAfterExit(command);
        } else if ("portable".equals(release) && !Arrays.asList(Main.getStartupArgs()).contains("nogui")) {
            // Portable GUI scripts detach javaw so that no console window stays open.
            var command = new ArrayList<String>();
            command.add(javaExecutable());
            command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
            command.addAll(List.of("-jar", applicationJar()));
            command.addAll(Arrays.asList(Main.getStartupArgs()));
            launchAfterExit(command);
        }
        System.exit(RESTART_EXIT_CODE);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").startsWith("Windows");
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", isWindows() ? "javaw.exe" : "java").toString();
    }

    private static String applicationJar() throws IOException {
        try {
            return Path.of(RestartLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    private static void launchAfterExit(List<String> command) throws IOException {
        var helper = new ArrayList<>(List.of(javaExecutable(), "-cp", applicationJar(),
                RestartLauncher.class.getName(), Long.toString(ProcessHandle.current().pid())));
        helper.addAll(command);
        new ProcessBuilder(helper).inheritIO().start();
    }

    // Wait outside PBH so the single-instance lock, HTTP port and database are all released.
    public static void main(String[] args) throws IOException {
        ProcessHandle.of(Long.parseLong(args[0])).ifPresent(parent -> parent.onExit().join());
        new ProcessBuilder(Arrays.copyOfRange(args, 1, args.length)).inheritIO().start();
    }
}
