package com.ghostchu.peerbanhelper.util.traversal.btstun;

import com.ghostchu.peerbanhelper.BanList;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.util.portmapper.PBHPortMapper;
import com.ghostchu.peerbanhelper.util.traversal.NatAddressProvider;
import com.ghostchu.peerbanhelper.util.traversal.forwarder.Forwarder;
import com.ghostchu.peerbanhelper.util.traversal.forwarder.TCPForwarderImpl;
import com.ghostchu.peerbanhelper.util.traversal.stun.MappingResult;
import com.ghostchu.peerbanhelper.util.traversal.stun.StunListener;
import com.ghostchu.peerbanhelper.util.traversal.stun.tunnel.StunTcpTunnel;
import com.ghostchu.peerbanhelper.util.traversal.stun.tunnel.StunTcpTunnelImpl;
import inet.ipaddr.HostName;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
public class BTStunInstance implements StunListener, AutoCloseable, NatAddressProvider {
    private final Downloader downloader;
    private final PBHPortMapper portMapper;
    private final BTStunManager manager;
    private final BanList banList;
    private final IPDBManager ipdb;
    @Getter
    private volatile StunTcpTunnel tunnel;
    @Getter
    private volatile @Nullable MappingResult directMapping;
    private int previousPort;
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("StunTcpTunnel-KeepAlive").factory());
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    @Nullable
    private volatile Forwarder tcpForwarder;
    private volatile @Nullable TranslationComponent shutdownReason = null;

    public BTStunInstance(BanList banList, PBHPortMapper portMapper, Downloader downloader, BTStunManager manager, Laboratory laboratory, IPDBManager ipdb) {
        this.banList = banList;
        this.portMapper = portMapper;
        this.downloader = downloader;
        this.manager = manager;
        this.ipdb = ipdb;
        if (!downloader.getFeatureFlags().contains(DownloaderFeatureFlag.LIVE_UPDATE_BT_PROTOCOL_PORT)) {
            throw new IllegalArgumentException(tlUI(Lang.AUTOSTUN_DOWNLOADER_NOT_SUPPORT_LIVE_UPDATE_PORT, downloader.getName()));
        }
    }

    void start() {
        sched.scheduleWithFixedDelay(() -> {
            try {
                if (shutdown.get()) return;
                restart();
            } catch (Exception e) {
                log.error(tlUI(Lang.BTSTUN_RESTART_FAILED, downloader.getName()), e);
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    synchronized void restart() {
        if (shutdown.get()) return;
        if (this.tunnel != null) {
            if (this.tunnel.isValid()) return;
            closeTunnel();
            // Keep the old mapping until its temporary port has been restored.
            if (previousPort > 0) return;
        }
        directMapping = null;
        shutdownReason = null;
        if (shutdown.get()) return;
        log.info(tlUI(Lang.BTSTUN_RESTART, downloader.getName()));
        this.tunnel = new StunTcpTunnelImpl(portMapper, this);
        this.tunnel.createMapping(ExternalSwitch.parseInt("pbh.btstun.localPort." + downloader.getId(), 0));
    }

    @Override
    public boolean useDirectMapping(MappingResult mapping) {
        if (mapping.interAddress().getPort() != mapping.outerAddress().getPort()) return false;
        try {
            var hostname = URI.create(downloader.getEndpoint()).getHost();
            if (hostname == null) return false;
            var host = InetAddress.getByName(hostname);
            if (host.isLoopbackAddress() || NetworkInterface.getByInetAddress(host) != null) {
                directMapping = mapping;
                return true;
            }
        } catch (IOException e) {
            log.debug("Cannot determine whether the downloader is on this host", e);
        }
        return false;
    }

    @Override
    public void onCreate(@NotNull InetSocketAddress inter, @NotNull InetSocketAddress outer) {
        if (shutdown.get()) return;
        var forwarderServerPort = inter.getPort();
        var downloaderShouldListenOn = outer.getPort();
        var downloaderHost = URI.create(downloader.getEndpoint()).getHost();
        String hostAddress = null;
        HostName hostName = new HostName(downloaderHost);
        if (hostName.isAddress()) {
            hostAddress = hostName.getAddress().toCompressedString();
        } else {
            try {
                hostAddress = InetAddress.getByName(hostName.getHost()).getHostAddress();
            } catch (UnknownHostException e) {
                log.debug(tlUI(Lang.AUTOSTUN_DOWNLOADER_UNABLE_RESOLVE_DOWNLOADER_HOST, downloader.getName(), e));
            }
        }

        if (hostAddress != null) {
            var ipAddrObj = IPAddressUtil.getIPAddress(hostAddress);
            if (!ipAddrObj.isLocal() && !ipAddrObj.isAnyLocal() && !ipAddrObj.isLoopback() && !ipAddrObj.isLinkLocal()
                    && !ipAddrObj.isZeroHost() && !ipAddrObj.isMulticast() && !ExternalSwitch.parseBoolean("pbh.btstun.allowPublicIpAsDownloaderHost", false)) {
                manager.unregister(downloader);
                close();
                this.shutdownReason = new TranslationComponent(Lang.AUTOSTUN_DOWNLOADER_HOST_NOT_LAN_ADDRESS, downloaderHost);
                log.warn(tlUI(Lang.AUTOSTUN_DOWNLOADER_HOST_NOT_LAN_ADDRESS, downloaderHost));
                return;
            }
        }

        if (directMapping != null && !startDirect(directMapping)) return;

        log.info(tlUI(Lang.BTSTUN_ON_TUNNEL_CREATED, downloader.getName(), inter.getHostString() + ":" + inter.getPort(), outer.getHostString() + ":" + outer.getPort()));
        if (directMapping != null) return;

        log.info(tlUI(Lang.BTSTUN_FORWARDER_CREATING, downloader.getName()));
        this.tcpForwarder = new TCPForwarderImpl(banList,
                ExternalSwitch.parseBoolean("pbh.btstun.ipv6support", true) ? "[::]" : "0.0.0.0",
                forwarderServerPort, downloaderHost, downloaderShouldListenOn, ipdb);
        tcpForwarder.start();
        try {
            if (downloader.getBTProtocolPort() != downloaderShouldListenOn) {
                log.info(tlUI(Lang.BTSTUN_MODIFY_DOWNLOADER_BT_PORT, downloader.getName(), downloaderShouldListenOn));
                downloader.setBTProtocolPort(downloaderShouldListenOn);
                log.info(tlUI(Lang.BTSTUN_TUNNEL_CREATE_SUCCESSFULLY, downloader.getName(), downloaderHost + ":" + downloaderShouldListenOn, inter.getHostString() + ":" + inter.getPort(), outer.getHostString() + ":" + outer.getPort()));
            }
        } catch (Exception e) {
            log.warn(tlUI(Lang.AUTOSTUN_DOWNLOADER_TUNNEL_UPDATE_PORT_FAILED, downloader.getName()), e);
            try {
                manager.unregister(downloader);
            } catch (Exception ex) {
                log.debug(tlUI(Lang.AUTOSTUN_DOWNLOADER_UNABLE_TO_CLOSE_UNCAUGHT, downloader.getName()), ex);
            }
        }
    }

    private int readDirectPort() {
        int port = downloader.getBTProtocolPort();
        if (port < 1 || port > 65535) {
            throw new IllegalStateException(tlUI(Lang.DOWNLOADER_FAILED_RETRIEVE_BT_PROTOCOL_PORT, downloader.getName(), port));
        }
        return port;
    }

    private boolean startDirect(MappingResult mapping) {
        int port = mapping.interAddress().getPort();
        try {
            int current = readDirectPort();
            if (current != port) {
                previousPort = current;
                log.info(tlUI(Lang.BTSTUN_MODIFY_DOWNLOADER_BT_PORT, downloader.getName(), port));
                downloader.setBTProtocolPort(port);
            }
            // Applying the preference is asynchronous. Verify the actual listener and NAT loopback.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!shutdown.get()) {
                try {
                    mapping.checkReachable();
                    return true;
                } catch (IOException e) {
                    if (System.nanoTime() >= deadline) throw e;
                    Thread.sleep(300);
                }
            }
        } catch (Exception e) {
            // Retire only this attempt. The instance scheduler will retry after cleanup.
            closeTunnel();
            onClose(e);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        return false;
    }

    @Override
    public void onClose(@Nullable Throwable throwable) {
        log.warn(tlUI(Lang.BTSTUN_ON_TUNNEL_CLOSE, downloader.getName()), throwable);
        if (throwable == null) {
            this.shutdownReason = null;
        } else {
            this.shutdownReason = new TranslationComponent(Lang.AUTOSTUN_DOWNLOADER_TUNNEL_ERRORED, throwable.getClass().getName() + ": " + throwable.getMessage());
        }
    }

    @Override
    public void onNotApplicable(@NotNull TranslationComponent reason) {
        try {
            close();
            this.shutdownReason = reason;
            log.warn(tlUI(Lang.BTSTUN_ON_TUNNEL_CLOSE_WITH_REASON, downloader.getName(), reason));
        } catch (Exception e) {
            log.error(tlUI(Lang.AUTOSTUN_DOWNLOADER_UNABLE_TO_SHUTDOWN), e);
        }
    }

    public @Nullable TranslationComponent getShutdownReason() {
        return shutdownReason;
    }

    public @Nullable Forwarder getTcpForwarder() {
        return tcpForwarder;
    }

    @Override
    public void close() {
        if (!shutdown.compareAndSet(false, true)) return;
        sched.shutdown();
        try {
            if (!Thread.holdsLock(this) && !sched.awaitTermination(10, TimeUnit.SECONDS)) {
                sched.shutdownNow();
            }
        } catch (InterruptedException e) {
            sched.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            closeTunnel();
        }
    }

    private void closeTunnel() {
        if (this.tunnel != null) {
            try {
                this.tunnel.close();
            } catch (Exception ignored) {
            }
        }
        var forwarder = tcpForwarder;
        tcpForwarder = null;
        if (forwarder != null) {
            try {
                forwarder.close();
            } catch (Exception e) {
                log.debug("Failed to close TCP forwarder", e);
            }
        }
        if (directMapping != null && previousPort > 0) {
            try {
                if (readDirectPort() == directMapping.interAddress().getPort()) {
                    downloader.setBTProtocolPort(previousPort);
                    if (readDirectPort() != previousPort) {
                        throw new IllegalStateException(tlUI(Lang.DOWNLOADER_FAILED_SAVE_BT_PROTOCOL_PORT, downloader.getName(), previousPort));
                    }
                }
                previousPort = 0;
            } catch (Exception e) {
                log.warn(tlUI(Lang.AUTOSTUN_DOWNLOADER_TUNNEL_UPDATE_PORT_FAILED, downloader.getName()), e);
            }
        }
    }

    @Override
    public @Nullable InetSocketAddress translate(@Nullable InetSocketAddress nattedAddress) {
        var forwarder = tcpForwarder;
        if (forwarder != null) {
            return forwarder.translate(nattedAddress);
        }
        return null;
    }
}
