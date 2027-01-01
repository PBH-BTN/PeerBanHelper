package com.ghostchu.peerbanhelper.util.ml;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerImpl;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.module.impl.rule.PeerScoringML;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class PeerScoringMLTest {

    private static final File TESTDATA_DIR = new File("src/test/resources/testdata/ml");

    @Test
    void goldenVectorsMatchPythonInferenceWithin1e6() throws IOException {
        File modelFile = new File(TESTDATA_DIR, "model.json.gz");
        File shaFile = new File(TESTDATA_DIR, "model.json.gz.sha256");
        File goldenFile = new File(TESTDATA_DIR, "golden_vectors.json");

        String expectedSha = Files.readString(shaFile.toPath(), StandardCharsets.UTF_8)
                .trim()
                .split("\\s+")[0];

        PeerScoringModel model = PeerScoringModel.loadFromFile(modelFile, expectedSha);
        assertEquals(PeerFeatureExtractor.FEATURE_NAMES, model.getFeatureNames());
        assertTrue(model.getNumTrees() > 0);

        JsonObject goldenRoot = JsonParser.parseString(
                Files.readString(goldenFile.toPath(), StandardCharsets.UTF_8)
        ).getAsJsonObject();
        double maxAllowedError = goldenRoot.get("max_abs_error").getAsDouble();
        JsonArray vectors = goldenRoot.getAsJsonArray("vectors");
        assertTrue(vectors.size() >= 10);

        double maxObservedDiff = 0.0;
        for (JsonElement el : vectors) {
            JsonObject vec = el.getAsJsonObject();
            JsonArray featArr = vec.getAsJsonArray("features");
            float[] features = new float[featArr.size()];
            for (int i = 0; i < featArr.size(); i++) {
                JsonElement v = featArr.get(i);
                features[i] = v.isJsonNull() ? Float.NaN : v.getAsFloat();
            }
            double expectedScore = vec.get("expected_score").getAsDouble();
            double actualScore = model.predictProba(features);
            double diff = Math.abs(actualScore - expectedScore);
            maxObservedDiff = Math.max(maxObservedDiff, diff);
            assertTrue(diff <= maxAllowedError,
                    "Inference mismatch: expected=" + expectedScore + ", actual=" + actualScore + ", diff=" + diff);
        }
        assertTrue(maxObservedDiff < 1e-6);
    }

    @Test
    void placeholderIdentitiesAndNegativeTrafficAreNormalized() {
        assertEquals("", PeerFeatureExtractor.normalizeIdentity(null));
        assertEquals("", PeerFeatureExtractor.normalizeIdentity(""));
        assertEquals("", PeerFeatureExtractor.normalizeIdentity("  N/A "));
        assertEquals("", PeerFeatureExtractor.normalizeIdentity("Unknown"));
        assertEquals("", PeerFeatureExtractor.normalizeIdentity("未知"));
        assertEquals("-qB4650-1234", PeerFeatureExtractor.normalizeIdentity("-qB4650-1234"));

        Torrent torrent = stubTorrent("hash1", 1_000_000_000L, 1.0, false);
        // Simulate Transmission returning -1 for unknown traffic and placeholder N/A peerId/clientName
        Peer peer = new PeerImpl(
                new PeerAddress("2001:db8::1", 51413, "2001:db8::1"),
                "N/A".getBytes(StandardCharsets.ISO_8859_1),
                "Unknown",
                -1L,
                -1L,
                -1L,
                -1L,
                0.0,
                null,
                false
        );

        IPGeoData geo = new IPGeoData();
        geo.setNetwork(new IPGeoData.NetworkData("CloudISP", "datacenter"));

        float[] features = PeerFeatureExtractor.extract(torrent, peer, -1L, -1L, 0L, 1, geo, 0.999);
        assertEquals(PeerFeatureExtractor.FEATURE_NAMES.size(), features.length);
        for (float f : features) {
            assertFalse(Float.isNaN(f));
            assertFalse(Float.isInfinite(f));
        }
        assertEquals(1.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("is_seeding")]);
        assertEquals(1.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("is_ipv6")]);
        assertEquals(1.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("is_datacenter_net")]);
        assertEquals(0.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("peer_id_len")]);
        assertEquals(0.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("peer_id_entropy")]);
        assertEquals(0.0f, features[PeerFeatureExtractor.FEATURE_NAMES.indexOf("peer_id_client_match")]);
    }

    @Test
    void checkModuleShadowEnforceAndGuardrails() throws IOException {
        PeerScoringModel model = PeerScoringModel.loadFromFile(new File(TESTDATA_DIR, "model.json.gz"), null);
        PeerScoringML module = new PeerScoringML();
        module.setActiveModelForTesting(model);

        Downloader downloader = stubDownloader("dl-1");
        PipelineTask<Object> task = new PipelineTask<>(CompletableFuture.completedFuture(null), null, "test");

        // Obvious leecher profile matching synthetic training distribution:
        // huge to_peer_traffic (2x torrent size), 0 progress, 0 upload back, mismatched peer_id/client
        Torrent publicTorrent = stubTorrent("pub-hash", 500_000_000L, 0.5, false);
        Peer leecher = new PeerImpl(
                new PeerAddress("198.51.100.22", 45000, "198.51.100.22"),
                "-qB4600-999988887777".getBytes(StandardCharsets.ISO_8859_1),
                "UnknownClient 0.1",
                0L,
                0L,
                500_000L,
                900_000_000L,
                0.0,
                new PeerFlag("d E"),
                false
        );

        // 1. Private torrent must be skipped when skipPrivateTorrents=true
        module.configureForTesting("enforce", 3600_000L, true, 1_048_576L, 0L, -1.0, -1.0, null);
        Torrent privateTorrent = stubTorrent("priv-hash", 500_000_000L, 0.5, true);
        CheckResult privRes = module.shouldBanPeer(privateTorrent, leecher, downloader, task);
        assertEquals(PeerAction.NO_ACTION, privRes.action());

        // 2. Shadow mode must NOT ban even on high score, but records shadowWouldBan=true
        module.configureForTesting("shadow", 3600_000L, true, 1_048_576L, 0L, -1.0, -1.0, null);
        CheckResult shadowRes = module.shouldBanPeer(publicTorrent, leecher, downloader, task);
        assertEquals(PeerAction.NO_ACTION, shadowRes.action());
        assertEquals(Boolean.TRUE, shadowRes.structuredData().get("shadowWouldBan"));

        // 3. Enforce mode must BAN_PERMISSIVE the leecher and provide topReasons & modelVersion
        module.configureForTesting("enforce", 3600_000L, true, 1_048_576L, 0L, -1.0, -1.0, null);
        CheckResult banRes = module.shouldBanPeer(publicTorrent, leecher, downloader, task);
        assertEquals(PeerAction.BAN_PERMISSIVE, banRes.action());
        assertEquals(3600_000L, banRes.duration());
        assertEquals(model.getVersion(), banRes.structuredData().get("modelVersion"));
        assertNotNull(banRes.structuredData().get("topReasons"));
        assertEquals(Boolean.FALSE, banRes.structuredData().get("trackedSwarmHit"));

        // 4. Newly-joined 0% progress peer on a large 10GB torrent with only 2 MiB uploaded must be protected by grace guardrail
        Torrent hugeTorrent = stubTorrent("huge-hash", 10_000_000_000L, 1.0, false);
        Peer freshJoiner = new PeerImpl(
                new PeerAddress("192.0.2.55", 51413, "192.0.2.55"),
                "-qB4650-111122223333".getBytes(StandardCharsets.ISO_8859_1),
                "qBittorrent/4.6.5",
                0L,
                0L,
                200_000L,
                2_097_152L,
                0.0,
                new PeerFlag("d E"),
                false
        );
        CheckResult graceRes = module.shouldBanPeer(hugeTorrent, freshJoiner, downloader, task);
        assertEquals(PeerAction.NO_ACTION, graceRes.action());
        assertEquals("zero_progress_grace", graceRes.structuredData().get("status"));

        // 5. Explainability produces ranked non-empty contributions and default LocalContext keeps rate ratio neutral
        float[] vec = PeerFeatureExtractor.extract(publicTorrent, leecher, 900_000_000L, 0L, 600L, 1, null, 0.999);
        assertEquals(1.0f, vec[PeerFeatureExtractor.FEATURE_NAMES.indexOf("upload_rate_vs_torrent_median")], 1e-5f);
        List<PeerScoringModel.FeatureContribution> top = model.explainTopFeatures(vec, 3);
        assertFalse(top.isEmpty());

        // 6. Auto mode prefers local file when present and falls back to BTN when absent
        com.ghostchu.peerbanhelper.btn.BtnNetwork btnNetwork = org.mockito.Mockito.mock(com.ghostchu.peerbanhelper.btn.BtnNetwork.class);
        com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilityPeerScoringModel btnAbility =
                org.mockito.Mockito.mock(com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilityPeerScoringModel.class);
        org.mockito.Mockito.when(btnAbility.getActiveModel()).thenReturn(model);
        java.util.Map<Class<? extends com.ghostchu.peerbanhelper.btn.ability.BtnAbility>, com.ghostchu.peerbanhelper.btn.ability.BtnAbility> map = new java.util.HashMap<>();
        map.put(com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilityPeerScoringModel.class, btnAbility);
        org.mockito.Mockito.when(btnNetwork.getAbilities()).thenReturn(map);

        // Missing local file + auto -> uses BTN model
        module.configureModelSourceForTesting("auto", new File(TESTDATA_DIR, "nonexistent.json.gz").getAbsolutePath(), "", btnNetwork);
        assertEquals("btn", module.getActiveModelSource());
        assertSame(model, module.getActiveModel());

        // Existing local file + auto -> prefers local file
        module.configureModelSourceForTesting("auto", new File(TESTDATA_DIR, "model.json.gz").getAbsolutePath(), "", btnNetwork);
        assertEquals("local", module.getActiveModelSource());
        assertNotNull(module.getActiveModel());

        // Explicit btn source -> uses BTN even if local file exists
        module.configureModelSourceForTesting("btn", new File(TESTDATA_DIR, "model.json.gz").getAbsolutePath(), "", btnNetwork);
        assertEquals("btn", module.getActiveModelSource());
    }

    @Test
    void reusesTrackedSwarmSessionStateAndFallsBackWhenMissing() throws IOException {
        PeerScoringModel model = PeerScoringModel.loadFromFile(new File(TESTDATA_DIR, "model.json.gz"), null);
        PeerScoringML module = new PeerScoringML();
        module.setActiveModelForTesting(model);
        module.configureForTesting("enforce", 3600_000L, true, 1_048_576L, 30L, -1.0, -1.0, null);

        var trackedSwarmService = org.mockito.Mockito.mock(com.ghostchu.peerbanhelper.databasent.service.TrackedSwarmService.class);
        module.setTrackedSwarmServiceForTesting(trackedSwarmService);

        Downloader downloader = stubDownloader("dl-1");
        Torrent publicTorrent = stubTorrent("pub-hash", 500_000_000L, 0.5, false);
        Peer reconnectedLeecher = new PeerImpl(
                new PeerAddress("198.51.100.22", 45000, "198.51.100.22"),
                "-qB4600-999988887777".getBytes(StandardCharsets.ISO_8859_1),
                "UnknownClient 0.1",
                0L,
                0L,
                500_000L,
                1_024L,
                0.0,
                new PeerFlag("d E"),
                false
        );
        PipelineTask<Object> task = new PipelineTask<>(CompletableFuture.completedFuture(null), null, "test");

        // Cache miss -> falls back to live peer snapshot (duration 0s < 30s)
        org.mockito.Mockito.when(trackedSwarmService.getCached(downloader, publicTorrent, reconnectedLeecher))
                .thenReturn(null);
        // With high live uploaded bytes to pass minTrafficBytes, duration guardrail still blocks
        Peer highTrafficFresh = new PeerImpl(
                new PeerAddress("198.51.100.22", 45000, "198.51.100.22"),
                "-qB4600-999988887777".getBytes(StandardCharsets.ISO_8859_1),
                "UnknownClient 0.1",
                0L,
                0L,
                500_000L,
                900_000_000L,
                0.0,
                new PeerFlag("d E"),
                false
        );
        CheckResult missRes = module.shouldBanPeer(publicTorrent, highTrafficFresh, downloader, task);
        assertEquals(PeerAction.NO_ACTION, missRes.action());
        assertEquals("below_min_observation", missRes.structuredData().get("status"));

        // Cache hit with small post-reconnect live traffic -> still passes minTrafficBytes and minObservationSeconds guardrails
        var entity = new com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity();
        entity.setUploaded(900_000_000L);
        entity.setDownloaded(0L);
        entity.setFirstTimeSeen(java.time.OffsetDateTime.now().minusSeconds(120));
        org.mockito.Mockito.when(trackedSwarmService.getCached(downloader, publicTorrent, reconnectedLeecher))
                .thenReturn(entity);

        CheckResult reconnectHitRes = module.shouldBanPeer(publicTorrent, reconnectedLeecher, downloader, task);
        assertEquals(Boolean.TRUE, reconnectHitRes.structuredData().get("trackedSwarmHit"));
        assertNull(reconnectHitRes.structuredData().get("status"));
        assertNotNull(reconnectHitRes.structuredData().get("score"));
        Object reconnectDur = reconnectHitRes.structuredData().get("sessionDurationSec");
        assertInstanceOf(Long.class, reconnectDur);
        assertTrue((Long) reconnectDur >= 100L);

        // Cache hit with high live offset -> passes guardrails and triggers BAN_PERMISSIVE
        org.mockito.Mockito.when(trackedSwarmService.getCached(downloader, publicTorrent, highTrafficFresh))
                .thenReturn(entity);

        CheckResult hitRes = module.shouldBanPeer(publicTorrent, highTrafficFresh, downloader, task);
        assertEquals(PeerAction.BAN_PERMISSIVE, hitRes.action());
        assertEquals(Boolean.TRUE, hitRes.structuredData().get("trackedSwarmHit"));
        Object durObj = hitRes.structuredData().get("sessionDurationSec");
        assertInstanceOf(Long.class, durObj);
        assertTrue((Long) durObj >= 100L);
    }

    @Test
    void nameBasedAlignmentHandlesSubsetReorderMissingAndRejectsDisjoint() throws IOException {
        // 1. Model trained on reordered subset (extractor has extra features inserted in between)
        String subsetJson = """
                {
                  "format": "sparkle3-peerml-gbdt-v1",
                  "version": "subset-v1",
                  "schema_version": 5,
                  "feature_names": ["share_ratio", "overdownload_ratio", "is_ipv6"],
                  "thresholds": {"shadow": 0.4, "enforce": 0.8},
                  "base_score": 0.0,
                  "trees": [
                    {"f": 0, "t": 0.5, "d": 1, "l": {"v": 1.2}, "r": {"v": -0.8}},
                    {"f": 1, "t": 1.0, "d": 0, "l": {"v": -0.5}, "r": {"v": 1.5}}
                  ]
                }
                """;
        PeerScoringModel subsetModel = PeerScoringModel.loadFromBytes(subsetJson.getBytes(StandardCharsets.UTF_8), null);
        assertFalse(subsetModel.isExactExtractorMatch());
        assertEquals(3, subsetModel.getMatchedFeatureCount());
        assertTrue(subsetModel.getMissingFeatures().isEmpty());

        float[] extracted = new float[PeerFeatureExtractor.FEATURE_NAMES.size()];
        extracted[PeerFeatureExtractor.FEATURE_NAMES.indexOf("overdownload_ratio")] = 2.0f;
        extracted[PeerFeatureExtractor.FEATURE_NAMES.indexOf("share_ratio")] = 0.1f;
        extracted[PeerFeatureExtractor.FEATURE_NAMES.indexOf("is_ipv6")] = 1.0f;

        float[] aligned = subsetModel.alignFromExtractor(extracted);
        assertArrayEquals(new float[]{0.1f, 2.0f, 1.0f}, aligned);
        double expected = 1.0 / (1.0 + Math.exp(-(1.2 + 1.5)));
        assertEquals(expected, subsetModel.predictProba(aligned), 1e-6);

        var byName = PeerFeatureExtractor.toFeatureMap(extracted);
        assertEquals(expected, subsetModel.predictProbaByName(byName), 1e-6);
        assertFalse(subsetModel.explainTopFeaturesByName(byName, 2).isEmpty());

        // 2. Model expects a feature missing from current extractor -> defaults to NaN and follows default_left
        String missingJson = """
                {
                  "format": "sparkle3-peerml-gbdt-v1",
                  "version": "future-v1",
                  "schema_version": 99,
                  "feature_names": ["overdownload_ratio", "future_unknown_feature"],
                  "thresholds": {"shadow": 0.4, "enforce": 0.8},
                  "base_score": 0.0,
                  "trees": [
                    {"f": 1, "t": 0.5, "d": 1, "l": {"v": 0.7}, "r": {"v": -0.9}}
                  ]
                }
                """;
        PeerScoringModel missingModel = PeerScoringModel.loadFromBytes(missingJson.getBytes(StandardCharsets.UTF_8), null);
        assertEquals(List.of("future_unknown_feature"), missingModel.getMissingFeatures());
        float[] alignedMissing = missingModel.alignFromExtractor(extracted);
        assertTrue(Float.isNaN(alignedMissing[1]));
        double expectedDefaultLeft = 1.0 / (1.0 + Math.exp(-0.7));
        assertEquals(expectedDefaultLeft, missingModel.predictProba(alignedMissing), 1e-6);
        assertEquals(expectedDefaultLeft, missingModel.predictProbaByName(java.util.Map.of("overdownload_ratio", 2.0f)), 1e-6);

        // 3. Disjoint model must be rejected
        String disjointJson = """
                {
                  "format": "sparkle3-peerml-gbdt-v1",
                  "version": "disjoint-v1",
                  "schema_version": 99,
                  "feature_names": ["nonexistent_a", "nonexistent_b"],
                  "trees": [{"v": 0.0}]
                }
                """;
        IOException ex = assertThrows(IOException.class,
                () -> PeerScoringModel.loadFromBytes(disjointJson.getBytes(StandardCharsets.UTF_8), null));
        assertTrue(ex.getMessage().contains("no recognized features"));
    }

    private static Torrent stubTorrent(String hash, long size, double progress, boolean isPrivate) {
        return new Torrent() {
            @Override
            public @NotNull String getId() {
                return hash;
            }

            @Override
            public @NotNull String getName() {
                return "test-torrent";
            }

            @Override
            public @NotNull String getHash() {
                return hash;
            }

            @Override
            public double getProgress() {
                return progress;
            }

            @Override
            public long getSize() {
                return size;
            }

            @Override
            public long getCompletedSize() {
                return (long) (size * progress);
            }

            @Override
            public long getRtUploadSpeed() {
                return 0;
            }

            @Override
            public long getRtDownloadSpeed() {
                return 0;
            }

            @Override
            public boolean isPrivate() {
                return isPrivate;
            }
        };
    }

    private static Downloader stubDownloader(String id) {
        return (Downloader) Proxy.newProxyInstance(
                Downloader.class.getClassLoader(),
                new Class<?>[]{Downloader.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "getName" -> "TestDownloader";
                    case "toString" -> "StubDownloader(" + id + ")";
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> null;
                }
        );
    }
}
