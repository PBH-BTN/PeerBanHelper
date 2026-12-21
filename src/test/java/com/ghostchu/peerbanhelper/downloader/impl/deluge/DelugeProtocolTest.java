package com.ghostchu.peerbanhelper.downloader.impl.deluge;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.bittorrent.tracker.TrackerImpl;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.downloader.DownloaderSpeedLimiter;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import inet.ipaddr.IPAddressString;
import okhttp3.OkHttpClient;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import raccoonfink.deluge.DelugeException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelugeProtocolTest {
    private static final String PREFIX = "peerbanhelperadapter.";
    private final Queue<String> replies = new ConcurrentLinkedQueue<>();
    private final Queue<JsonObject> requests = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private MockedStatic<Main> main;
    private Deluge adapter;

    @BeforeEach
    void setUp() throws Exception {
        main = mockStatic(Main.class);
        var yaml = new YamlConfiguration();
        yaml.set("banlist-remapping.ipv4.enabled", true);
        yaml.set("banlist-remapping.ipv4.remap-range", 24);
        main.when(Main::getMainConfig).thenReturn(yaml);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/json", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonObject req = JsonParser.parseString(body).getAsJsonObject();
                requests.add(req);
                var reply = replies.poll();
                if (!"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type")) || reply == null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                String json = "{\"id\":" + req.get("id") + "," + reply + "}";
                byte[] response = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var config = new Deluge.Config();
        config.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
        config.setRpcUrl("/json");
        config.setPassword("test");
        config.setVerifySsl(true);
        config.setIncrementBan(true);
        config.setIgnorePrivate(true);
        var http = mock(HTTPUtil.class);
        when(http.newBuilderForDownloader()).thenReturn(new OkHttpClient.Builder().cookieJar(new HTTPUtil.PBHCookieJar()));
        when(http.disableSSLVerify(any(), eq(false))).thenAnswer(call -> call.getArgument(0));
        adapter = new Deluge("test", config, null, http, address -> null);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        main.close();
        assertTrue(requests.isEmpty(), requests::toString);
        assertTrue(replies.isEmpty(), replies::toString);
    }

    private void reply(String result) {
        replies.add("\"result\":" + result + ",\"error\":null");
    }

    private String params(String method) {
        var request = requests.remove();
        assertEquals(method, request.get("method").getAsString());
        return request.get("params").toString();
    }

    private void login(String... optional) {
        var methods = new ArrayList<>(List.of("replace_blocklist", "ban_ips", "unban_ips", "get_active_torrents_info"));
        methods.addAll(List.of(optional));
        reply("true");
        reply(new Gson().toJson(methods.stream().map(name -> PREFIX + name).toList()));
        assertTrue(adapter.login0().success());
        params("auth.login");
        params("system.listMethods");
    }

    @Test
    void idlePeerProgressAndPrivateFiltering() {
        login("get_torrents_info");
        reply("""
                [{"priv":true},{"id":"a","name":"test","info_hash":"a","progress":75,"size":20,"completed_size":15,
                "peers":[{"ip":"192.0.2.1","port":1234,"peer_id":"2d4c54323038302d","client_name":"libtorrent",
                "total_download":2,"total_upload":3,"payload_down_speed":0,"payload_up_speed":0,
                "progress":25,"progress_ppm":250000,"flags":131104,"source":2}]}]
                """);
        var torrents = adapter.getTorrents();
        params(PREFIX + "get_active_torrents_info");
        assertEquals(1, torrents.size());
        assertEquals(0.75, torrents.getFirst().getProgress());
        var peer = adapter.getPeers(torrents.getFirst()).getFirst();
        assertEquals("-LT2080-", peer.getPeerId());
        assertEquals(0.25, peer.getProgress());
        assertFalse(peer.isHandshaking());
        assertTrue(peer.getFlags().isUtpSocket());
        assertTrue(peer.getFlags().isLocalConnection());
        assertTrue(peer.getFlags().isFromDHT());
        reply("""
                [{"id":"b","name":"paused","info_hash":"b","progress":0,"size":30,"completed_size":0,"priv":true}]
                """);
        var paused = adapter.getAllTorrents().getFirst();
        params(PREFIX + "get_torrents_info");
        assertTrue(paused.isPrivate());
        reply("""
                {"trackers":[{"url":"a","tier":3},{"url":"b","tier":0},{"url":"c","tier":3}]}
                """);
        var groups = adapter.getTrackers(paused);
        assertEquals("[\"b\",[\"trackers\"]]", params("core.get_torrent_status"));
        assertEquals(List.of(new TrackerImpl("b"), new TrackerImpl(List.of("a", "c"))), groups);
        reply("null");
        adapter.setTrackers(paused, groups);
        assertEquals("""
                ["b",[{"url":"b","tier":0},{"url":"a","tier":1},{"url":"c","tier":1}]]""",
                params("core.set_torrent_trackers"));
    }

    @Test
    void overlappingBansAndStaleRevision() {
        login("update_blocklist");
        assertTrue(adapter.getFeatureFlags().contains(DownloaderFeatureFlag.RANGE_BAN_IP));
        var a = new IPAddressString("198.51.100.1").getAddress();
        var b = new IPAddressString("198.51.100.2").getAddress();
        var v6 = new IPAddressString("2001:db8::/64").getAddress();
        reply("{\"revision\":\"v1\"}");
        adapter.setBanList(List.of(a, b, v6), null, null, true);
        var full = params(PREFIX + "replace_blocklist");
        assertTrue(full.contains("198.51.100.0/24"), full);
        assertTrue(full.contains("2001:db8::/64"), full);
        reply("{\"stale\":true}");
        reply("{\"revision\":\"v2\"}");
        adapter.setBanList(List.of(b, v6), List.of(), List.of(), false);
        var delta = params(PREFIX + "update_blocklist");
        assertTrue(delta.contains("198.51.100.1"));
        assertFalse(delta.contains("/24"));
        assertTrue(delta.contains("v1"));
        assertTrue(params(PREFIX + "replace_blocklist").contains("198.51.100.0/24"));
        replies.add("\"error\":{\"code\":1,\"message\":\"failed\"}");
        assertThrows(DelugeException.class, () -> adapter.setBanList(List.of(), List.of(), List.of(), false));
        params(PREFIX + "update_blocklist");
        reply("{\"revision\":\"v3\"}");
        adapter.setBanList(List.of(), List.of(), List.of(), false);
        assertEquals("[[]]", params(PREFIX + "replace_blocklist"));
    }

    @Test
    void legacyAdapterUsesSingleIps() {
        login();
        assertEquals(List.of(DownloaderFeatureFlag.UNBAN_IP), adapter.getFeatureFlags());
        var a = new IPAddressString("198.51.100.1").getAddress();
        reply("{}");
        adapter.setBanList(List.of(a), null, null, true);
        assertFalse(params(PREFIX + "replace_blocklist").contains("/"));
        reply("{}");
        var b = new IPAddressString("198.51.100.2").getAddress();
        adapter.setBanList(List.of(a, b), List.of(), List.of(), false);
        assertTrue(params(PREFIX + "ban_ips").contains("198.51.100.2"));
        reply("{}");
        adapter.setBanList(List.of(), List.of(), List.of(), false);
        assertEquals("[[]]", params(PREFIX + "replace_blocklist"));
    }

    @Test
    void networkSettingsAndStatistics() {
        login("get_network_config", "set_network_config", "get_session_totals");
        assertTrue(adapter.getFeatureFlags().contains(DownloaderFeatureFlag.LIVE_UPDATE_BT_PROTOCOL_PORT));
        assertTrue(adapter.getFeatureFlags().contains(DownloaderFeatureFlag.TRAFFIC_STATS));
        reply("{\"listen_port\":1234}");
        assertEquals(1234, adapter.getBTProtocolPort());
        params(PREFIX + "get_network_config");
        reply("{}");
        adapter.setBTProtocolPort(5678);
        assertEquals("[{\"listen_port\":5678}]", params(PREFIX + "set_network_config"));
        assertThrows(IllegalArgumentException.class, () -> adapter.setBTProtocolPort(0));
        reply("{\"total_payload_upload\":123,\"total_payload_download\":456}");
        assertEquals(123, adapter.getStatistics().totalUploaded());
        params(PREFIX + "get_session_totals");
        reply("{\"max_upload_speed\":1.5,\"max_download_speed\":2}");
        assertEquals(new DownloaderSpeedLimiter(1536, 2048), adapter.getSpeedLimiter());
        params("core.get_config");
        reply("null");
        adapter.setSpeedLimiter(new DownloaderSpeedLimiter(1536, 0));
        assertEquals("[{\"max_download_speed\":-1.0,\"max_upload_speed\":1.5}]", params("core.set_config"));
    }
}
