package com.ghostchu.peerbanhelper.util.traversal.stun.tunnel;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.MiscUtil;
import com.ghostchu.peerbanhelper.util.portmapper.PBHPortMapper;
import com.ghostchu.peerbanhelper.util.portmapper.Protocol;
import com.ghostchu.peerbanhelper.util.traversal.stun.MappingResult;
import com.ghostchu.peerbanhelper.util.traversal.stun.StunListener;
import com.ghostchu.peerbanhelper.util.traversal.stun.StunSocketTool;
import com.ghostchu.peerbanhelper.util.traversal.stun.TcpStunClient;
import io.javalin.Javalin;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardSocketOptions;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
public class StunTcpTunnelImpl implements StunTcpTunnel {
    private final StunListener stunListener;
    private final ScheduledExecutorService keepAliveService = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("StunTcpTunnel-KeepAlive").factory());
    private final AtomicBoolean valid = new AtomicBoolean(false);
    private final PBHPortMapper pbhPortMapper;
    private final String testHost;
    private Socket keepAliveSocket;
    private long startedAt;
    private volatile long lastSuccessHeartbeatAt;
    private int keepAliveConsecutiveFailures = 0;
    private int localPort;

    public StunTcpTunnelImpl(PBHPortMapper pbhPortMapper, StunListener stunListener) {
        this.pbhPortMapper = pbhPortMapper;
        this.stunListener = stunListener;
        this.testHost = ExternalSwitch.parse("pbh.stunTcpTunnel.testHost", "qq.com");
    }

    @Override
    public void createMapping(int localPort) {
        startedAt = System.currentTimeMillis();
        if (localPort == 0) {
            localPort = MiscUtil.randomAvailablePort();
        }
        this.localPort = localPort;
        pbhPortMapper.mapPort(localPort, Protocol.TCP, "PeerBanHelper STUN Hole Puncher (TCP/" + localPort + ")").join();
        TcpStunClient tcpStunClient = new TcpStunClient(Main.getMainConfig().getStringList("stun.tcp-servers"), "0.0.0.0", localPort);
        var mappingResult = tcpStunClient.getMapping();
        var interResult = mappingResult.interAddress();
        var outerResult = mappingResult.outerAddress();
        log.debug("STUN CreateMapping: Inter address: {}, Outer address: {}", interResult, outerResult);
        try {
            boolean direct = stunListener.useDirectMapping(mappingResult);
            if (direct) {
                // Linux cannot bind a new outbound socket once the downloader is listening.
                try {
                    getKeepAliveSocket(interResult.getHostString(), interResult.getPort());
                } catch (IOException e) {
                    log.debug("Direct mapping will rely on TCP reachability checks", e);
                    closeKeepAliveSocket();
                }
            } else if (Main.getMainConfig().getBoolean("stun.available-test", true)) {
                var testPass = testMapping(interResult, outerResult);
                if (!testPass) {
                    stunListener.onNotApplicable(new TranslationComponent(Lang.AUTOSTUN_DOWNLOADER_TUNNEL_TEST_FAILED));
                    return;
                }
            }
            stunListener.onCreate(interResult, outerResult);
            if (keepAliveService.isShutdown()) return;
            keepAliveService.scheduleAtFixedRate(() -> keepAliveNATTunnel(mappingResult, direct), 1, 10, TimeUnit.SECONDS);
            valid.set(true);
        } catch (IOException e) {
            log.error("Failed to test mapping with outer address: {}", outerResult, e);
            stunListener.onClose(e);
        }
    }

    private boolean testMapping(InetSocketAddress interResult, InetSocketAddress outerResult) throws IOException {
        Javalin testServer = Javalin.create(config -> {
            config.startup.showJavalinBanner = false;
            config.startup.startupWatcherEnabled = false;
            config.concurrency.useVirtualThreads = true;
            config.routes.get("/test", ctx -> ctx.status(204));
        });
        try {
            testServer.start(interResult.getHostString(), interResult.getPort());
        } catch (RuntimeException e) {
            throw new IOException("Failed to start STUN mapping test server on " + interResult, e);
        }
        // use raw socket to send http request to test mapping
        try (Socket httpSocket = new Socket()) {
            //httpSocket.setSoLinger(true, 0);
            httpSocket.connect(outerResult, 5000);
            String request = "GET /test HTTP/1.1\r\n" +
                    "Host: " + interResult.getHostString() + "\r\n" +
                    "Connection: close\r\n" +
                    "\r\n";
            httpSocket.getOutputStream().write(request.getBytes());
            httpSocket.getOutputStream().flush();
            // Read response
            byte[] buffer = new byte[1024];
            int bytesRead = httpSocket.getInputStream().read(buffer);
            if (bytesRead > 0) {
                String response = new String(buffer, 0, bytesRead);
                log.debug("Received response: {}", response);
                return response.contains("204");
            } else {
                log.warn("No response received from the test mapping request.");
                return false;
            }
        } finally {
            testServer.stop();
        }
    }

    @Override
    public boolean isValid() {
        return valid.get();
    }

    @Override
    public long getLastSuccessHeartbeatAt() {
        return lastSuccessHeartbeatAt;
    }

    @Override
    public long getStartedAt() {
        return startedAt;
    }

    private void keepAliveNATTunnel(MappingResult mapping, boolean direct) {
        var keepAliveHost = mapping.interAddress().getHostString();
        int keepAlivePort = mapping.interAddress().getPort();
        try {
            // A direct mapping can remain reachable after the outbound keeper closes.
            if (!direct || keepAliveSocket != null) sendKeepAlive(keepAliveHost, keepAlivePort, direct);
            if (direct) mapping.checkReachable();
            lastSuccessHeartbeatAt = System.currentTimeMillis();
            keepAliveConsecutiveFailures = 0;
        } catch (IOException e) {
            int maxAllowedRetries = ExternalSwitch.parseInt("pbh.stunTcpTunnel.maxKeepAliveFailures", 5);
            keepAliveConsecutiveFailures++;
            log.warn(tlUI(Lang.AUTOSTUN_KEEP_ALIVE_FAILED_RETRYING, keepAliveHost + ":" + keepAlivePort, keepAliveConsecutiveFailures, maxAllowedRetries, e.getMessage()));
            if (keepAliveConsecutiveFailures >= maxAllowedRetries) {
                log.error(tlUI(Lang.AUTOSTUN_KEEP_ALIVE_FAILED_TOO_MANY_FAILS, keepAliveHost + ":" + keepAlivePort));
                valid.set(false);
                stunListener.onClose(new IOException(tlUI(Lang.AUTOSTUN_KEEP_ALIVE_FAILED_TOO_MANY_FAILS_CLOSE_REASON)));
            }
        }
    }

    private void sendKeepAlive(String host, int port, boolean direct) throws IOException {
        try {
            Socket socket = getKeepAliveSocket(host, port);
            socket.getOutputStream().write(("HEAD / HTTP/1.1\r\nHost: " + testHost + "\r\nUser-Agent: PeerBanHelper-NAT-Keeper/1.0\r\nConnection: keep-alive\r\n\r\n").getBytes());
            socket.getOutputStream().flush();
            if (socket.getInputStream().read(new byte[1024]) < 0) closeKeepAliveSocket();
        } catch (IOException e) {
            closeKeepAliveSocket();
            if (!direct) throw e;
        }
    }

    private Socket getKeepAliveSocket(String keepAliveHost, int keepAlivePort) throws IOException {
        if (this.keepAliveSocket != null && this.keepAliveSocket.isConnected() && !this.keepAliveSocket.isClosed()) {
            return keepAliveSocket;
        }
        this.keepAliveSocket = StunSocketTool.getSocket();
        log.debug("Creating keep-alive socket for NAT traversal keep-alive from {}:{}", keepAliveHost, keepAlivePort);
        this.keepAliveSocket.bind(new InetSocketAddress(keepAliveHost, keepAlivePort));
        if (keepAliveSocket.supportedOptions().contains(StandardSocketOptions.SO_REUSEPORT)) {
            keepAliveSocket.setOption(StandardSocketOptions.SO_REUSEPORT, true);
        }
        if (keepAliveSocket.supportedOptions().contains(StandardSocketOptions.SO_REUSEADDR)) {
            keepAliveSocket.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        }
        keepAliveSocket.connect(new InetSocketAddress(testHost, 80), 1000);
        keepAliveSocket.setSoTimeout(3000);
        return keepAliveSocket;
    }


    @Override
    public synchronized void close() {
        if (keepAliveService.isShutdown()) return;
        valid.set(false);
        keepAliveService.close();
        stunListener.onClose(null);
        if (localPort > 0) {
            pbhPortMapper.unmapPort(localPort, Protocol.TCP);
        }
        closeKeepAliveSocket();
    }

    private void closeKeepAliveSocket() {
        if (keepAliveSocket != null) {
            try {
                keepAliveSocket.close();
            } catch (IOException ignored) {
            }
            keepAliveSocket = null;
        }
    }
}
