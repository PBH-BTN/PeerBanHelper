package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.qbpbhse;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.QBittorrentTorrent;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.JsonObject;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QBittorrentPBHSETest {
    private static final String PREFIX = """
            {"method":"STARTS_WITH","content":"-hp"}""";
    private static final String NAME = """
            {"method":"CONTAINS","content":"SP ."}""";

    @Test
    void preservesCaseFoldingAndWhitespace() {
        var patterns = QBittorrentPBHSERuleSync.patterns(List.of(PREFIX, NAME,
                """
                {"method":"REGEX","content":"Ab|Cd"}"""), false);
        assertTrue(Pattern.compile(patterns.get(0)).matcher("-HP1234-").find());
        assertFalse(Pattern.compile(patterns.get(0)).matcher("a-hp").find());
        assertTrue(Pattern.compile(patterns.get(1)).matcher("xxxsp .").find());
        assertFalse(Pattern.compile(patterns.get(1)).matcher("xxxSP X").find());
        assertFalse(Pattern.compile(patterns.get(2)).matcher("Abc").find());
    }

    @Test
    void skipsExtendedRulesIndividually() {
        var mixed = List.of(PREFIX,
                """
                {"method":"EQUALS","content":"-hp","if":false}""",
                """
                {"method":"CONTAINS","content":"x","if":{"method":"EQUALS","content":"y"}}""",
                """
                {"method":"EQUALS","content":"-hp","hit":"FALSE"}""",
                """
                {"method":"STARTS_WITH","content":"a","miss":"TRUE"}""", NAME);
        for (boolean peerId : List.of(true, false)) {
            assertEquals(QBittorrentPBHSERuleSync.patterns(List.of(PREFIX, NAME), peerId),
                    QBittorrentPBHSERuleSync.patterns(mixed, peerId));
        }
    }

    @Test
    void peerIdPatternsIgnoreTheRandomTwelveBytes() {
        var patterns = QBittorrentPBHSERuleSync.patterns(List.of(PREFIX,
                """
                {"method":"CONTAINS","content":"1234"}""",
                """
                {"method":"ENDS_WITH","content":"34-"}""",
                """
                {"method":"EQUALS","content":"-hp1234-"}"""), true);
        assertEquals(4, patterns.size());
        for (String regex : patterns) {
            Pattern pattern = Pattern.compile(regex);
            assertTrue(pattern.matcher("-HP1234-0123456789\n\0").find(), regex);
            assertFalse(pattern.matcher("-XX1111-0000-HP1234-").find(), regex);
        }
    }

    @Test
    void invalidExtensionsFallBackToStandardFields() {
        var peer = QBittorrentPBHSEPeer.parse(JsonUtil.readObject("""
                {"client":"fallback","peer_id_client":"-test-","ext_raw_peer_id_client":"!",
                 "ext_raw_peer_name_client":"/w=="}"""));
        assertNull(peer.getRawPeerId());
        assertEquals("-test-", peer.getPeerId());
        assertEquals("fallback", peer.getClientName());
    }

    @Test
    void rejectedRulesDoNotInterruptScanningOrRetryEveryWave() {
        var profile = new YamlConfiguration();
        profile.set("module.peer-id-blacklist.enabled", true);
        profile.set("module.peer-id-blacklist.banned-peer-id", List.of(PREFIX));
        var attempts = new AtomicInteger();
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            boolean post = chain.request().method().equals("POST");
            if (post) attempts.incrementAndGet();
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(post ? 400 : 200).message("test").body(ResponseBody.create("""
                    {"shield_peer_id_rules":[],"shield_client_name_rules":[]}""", null)).build();
        }).build();
        var config = new QBittorrentPBHSEConfigImpl();
        config.setSyncRules(true);
        var sync = new QBittorrentPBHSERuleSync(client, "http://localhost/api/v2", config);
        sync.sync(profile);
        sync.sync(profile);
        assertEquals(1, attempts.get());
    }

    @Test
    void roundTripsConfigurationAndSyncsOnlyDuringScans() {
        var profile = new YamlConfiguration();
        profile.set("module.peer-id-blacklist.enabled", true);
        profile.set("module.peer-id-blacklist.banned-peer-id", List.of(PREFIX));
        profile.set("module.client-name-blacklist.enabled", true);
        profile.set("module.client-name-blacklist.banned-client-name", List.of(NAME));
        var remote = JsonUtil.readObject("""
                {"shield_peer_id_rules":[{"comment":"manual","matchType":"equals","pattern":"keep","enabled":false},
                 {"comment":"PEERBANHELPER-PUSH-RULE","matchType":"equals","pattern":"old","enabled":true}],
                 "shield_client_name_rules":[],"shield_ignore_private_torrents":true}""");
        List<JsonObject> writes = new ArrayList<>();
        HTTPUtil http = mock(HTTPUtil.class);
        when(http.newBuilderForDownloader()).thenAnswer(_ -> new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            String response = switch (request.url().encodedPath()) {
                case "/api/v2/app/buildInfo" -> "{\"libtorrent\":\"2.0\"}";
                case "/api/v2/app/version" -> "v5.3.1";
                case "/api/v2/app/preferences" -> remote.toString();
                case "/api/v2/app/setPreferences" -> {
                    var form = (FormBody) request.body();
                    if (form.size() > 0) {
                        var changes = JsonUtil.readObject(form.value(0));
                        if (changes.keySet().stream().anyMatch(key -> key.startsWith("shield_"))) {
                            writes.add(changes);
                            changes.entrySet().forEach(entry -> remote.add(entry.getKey(), entry.getValue()));
                        }
                    }
                    yield "";
                }
                case "/api/v2/torrents/info" -> "[]";
                case "/api/v2/sync/torrentPeers" -> """
                        {"peers":{"192.0.2.1:1":{"ip":"192.0.2.1","port":1,"client":"formatted",
                        "ext_raw_peer_id_client":"LUhQMTIzNC0wMTIzNDU2Nzg5YWI=","ext_raw_peer_name_client":"cmF3",
                        "ext_peer_info":{"rtt":42},"ext_se_socialext_info":{"test":true}},
                        "192.0.2.2:2":{"ip":"192.0.2.2","connection":"Web"}}}""";
                default -> throw new AssertionError(request.url());
            };
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                    .message("OK").body(ResponseBody.create(response, null)).build();
        }));
        try (var main = mockStatic(Main.class)) {
            main.when(Main::getProfileConfig).thenReturn(profile);
            main.when(Main::getMainConfig).thenReturn(new YamlConfiguration());
            var config = JsonUtil.readObject("""
                    {"type":"qbpbhse","endpoint":"http://localhost","syncRules":true}""");
            var qb = QBittorrentPBHSE.loadFromConfig("test", config, null, http, _ -> null);
            var saved = qb.saveDownloader();
            assertEquals("qbpbhse", saved.getString("type"));
            assertTrue(QBittorrentPBHSEConfigImpl.readFromYaml(saved, "test").isSyncRules());
            assertTrue(qb.login().success());
            assertTrue(writes.isEmpty());
            qb.getTorrents();
            qb.getTorrents();
            qb.login();
            qb.getTorrents();
            assertEquals(1, writes.size());
            assertEquals(2, writes.getFirst().size());
            assertEquals(2, remote.getAsJsonArray("shield_peer_id_rules").size());
            var pushed = remote.getAsJsonArray("shield_peer_id_rules").get(1).getAsJsonObject();
            assertEquals("PEERBANHELPER-PUSH-RULE", pushed.get("comment").getAsString());
            assertNotEquals("old", pushed.get("pattern").getAsString());
            assertEquals("PEERBANHELPER-PUSH-RULE", remote.getAsJsonArray("shield_client_name_rules")
                    .get(0).getAsJsonObject().get("comment").getAsString());
            var torrent = new QBittorrentTorrent();
            torrent.setHash("test");
            var peers = qb.getPeers(torrent);
            assertEquals(1, peers.size());
            var peer = assertInstanceOf(QBittorrentPBHSEPeer.class, peers.getFirst());
            assertEquals(20, peer.getRawPeerId().length);
            assertEquals("-HP1234-", peer.getPeerId());
            assertEquals("raw", peer.getClientName());
            assertEquals(42, peer.getPeerInfo().get("rtt").getAsInt());
            assertTrue(peer.getSocialExtInfo().get("test").getAsBoolean());
            profile.set("module.peer-id-blacklist.enabled", false);
            qb.getTorrents();
            assertEquals(1, writes.getLast().size());
            var remaining = remote.getAsJsonArray("shield_peer_id_rules");
            assertEquals(1, remaining.size());
            assertEquals("manual", remaining.get(0).getAsJsonObject().get("comment").getAsString());
            remote.addProperty("shield_ignore_private_torrents", false);
            saved.set("ignore-private", true);
            var privateConflict = QBittorrentPBHSE.loadFromConfig("test", saved, null, http, _ -> null);
            privateConflict.getTorrents();
            assertTrue(remote.getAsJsonArray("shield_client_name_rules").isEmpty());
            assertFalse(remote.get("shield_ignore_private_torrents").getAsBoolean());
            privateConflict.close();
            qb.login();
            qb.getTorrents();
            assertEquals(1, remote.getAsJsonArray("shield_client_name_rules").size());
            saved.set("sync-rules", false);
            var disabled = QBittorrentPBHSE.loadFromConfig("test", saved, null, http, _ -> null);
            disabled.getTorrents();
            assertTrue(remote.getAsJsonArray("shield_client_name_rules").isEmpty());
            disabled.close();
            qb.close();
        }
    }
}
