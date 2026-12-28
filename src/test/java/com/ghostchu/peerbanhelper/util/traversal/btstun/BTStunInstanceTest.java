package com.ghostchu.peerbanhelper.util.traversal.btstun;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.text.TextManager;
import com.ghostchu.peerbanhelper.util.portmapper.PBHPortMapper;
import com.ghostchu.peerbanhelper.util.traversal.forwarder.TCPForwarderImpl;
import com.ghostchu.peerbanhelper.util.traversal.stun.MappingResult;
import com.ghostchu.peerbanhelper.util.traversal.stun.StunSocketTool;
import com.ghostchu.peerbanhelper.util.traversal.stun.TcpStunClient;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BTStunInstanceTest {
    private final Downloader downloader = mock(Downloader.class);
    private final PBHPortMapper mapper = mock(PBHPortMapper.class);
    private final AtomicInteger port = new AtomicInteger(6881);

    private BTStunInstance instance() {
        when(downloader.getFeatureFlags()).thenReturn(List.of(DownloaderFeatureFlag.LIVE_UPDATE_BT_PROTOCOL_PORT));
        when(downloader.getEndpoint()).thenReturn("http://127.0.0.1:8080");
        when(downloader.getBTProtocolPort()).thenAnswer(i -> port.get());
        when(mapper.mapPort(anyInt(), any(), anyString())).thenReturn(CompletableFuture.completedFuture(true));
        return new BTStunInstance(null, mapper, downloader, null, null, null);
    }

    @Test
    void onlyLocalPortPreservingMappingsAreDirect() {
        try (var instance = instance()) {
            var local = new InetSocketAddress("127.0.0.1", 44055);
            assertFalse(instance.useDirectMapping(new MappingResult(local, new InetSocketAddress("127.0.0.1", 45066))));
            when(downloader.getEndpoint()).thenReturn("http://192.0.2.42:8080");
            assertFalse(instance.useDirectMapping(new MappingResult(local, local)));
            assertNull(instance.getDirectMapping());
        }
    }

    private void bindOnUpdate(ServerSocket listener) {
        doAnswer(i -> {
            port.set(i.getArgument(0));
            if (!listener.isBound()) listener.bind(new InetSocketAddress("127.0.0.1", port.get()));
            return null;
        }).when(downloader).setBTProtocolPort(anyInt());
    }

    @Test
    void directListenerIsCheckedWithoutAForwarderAndRestoredOnClose() throws Exception {
        try (var listener = new ServerSocket(); var instance = instance()) {
            bindOnUpdate(listener);
            restart(instance, "127.0.0.1");
            assertTrue(instance.getTunnel().isValid());
            assertNull(instance.getTcpForwarder());
            assertEquals(instance.getDirectMapping().interAddress().getPort(), listener.getLocalPort());
            for (int i = 0; i < 50 && instance.getTunnel().getLastSuccessHeartbeatAt() == 0; i++) Thread.sleep(50);
            assertTrue(instance.getTunnel().getLastSuccessHeartbeatAt() > 0);
        }
        assertEquals(6881, port.get());
        verify(mapper, never()).close();
    }

    @Test
    void translatedPortStillUsesForwarder() {
        try (var forwarders = mockConstruction(TCPForwarderImpl.class);
             var text = mockStatic(TextManager.class)) {
            try (var instance = instance()) {
                var local = new InetSocketAddress("127.0.0.1", 44055);
                var outer = new InetSocketAddress("127.0.0.1", 45066);
                assertFalse(instance.useDirectMapping(new MappingResult(local, outer)));
                instance.onCreate(local, outer);
                verify(forwarders.constructed().getFirst()).start();
                verify(downloader).setBTProtocolPort(45066);
            }
            verify(forwarders.constructed().getFirst()).close();
        }
    }

    @Test
    void manualChangeIsPreservedOnClose() throws Exception {
        try (var listener = new ServerSocket(); var instance = instance()) {
            bindOnUpdate(listener);
            restart(instance, "127.0.0.1");
            assertTrue(instance.getTunnel().isValid());
            port.set(45066);
        }
        assertEquals(45066, port.get());
    }

    @Test
    void failedMappedPortCheckRollsBackEvenIfLocalListenerWorks() throws Exception {
        try (var listener = new ServerSocket(); var instance = instance()) {
            bindOnUpdate(listener);
            restart(instance, "127.0.0.2");
            assertTrue(listener.isBound());
            assertFalse(instance.getTunnel().isValid());
            assertNotNull(instance.getShutdownReason());
            assertEquals(6881, port.get());
        }
    }

    @Test
    void acceptedSettingWithoutAListenerIsNotValid() throws Exception {
        try (var instance = instance()) {
            doAnswer(i -> port.getAndSet(i.getArgument(0))).when(downloader).setBTProtocolPort(anyInt());
            restart(instance, "127.0.0.1");
            assertFalse(instance.getTunnel().isValid());
            assertNotNull(instance.getShutdownReason());
            assertEquals(6881, port.get());
        }
    }

    private void restart(BTStunInstance instance, String mappedHost) {
        try (var main = mockStatic(Main.class, CALLS_REAL_METHODS);
             var text = mockStatic(TextManager.class);
             var sockets = mockStatic(StunSocketTool.class);
             var stun = mockConstruction(TcpStunClient.class, (client, context) -> {
                 int mappedPort = (int) context.arguments().get(2);
                 when(client.getMapping()).thenReturn(new MappingResult(
                         new InetSocketAddress("127.0.0.1", mappedPort),
                         new InetSocketAddress(mappedHost, mappedPort)));
             })) {
            main.when(Main::getMainConfig).thenReturn(new YamlConfiguration());
            sockets.when(StunSocketTool::getSocket).thenThrow(new IOException("No outbound keeper"));
            instance.restart();
        }
    }
}
