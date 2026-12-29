package com.ghostchu.peerbanhelper.btn.ability.impl;

import com.ghostchu.peerbanhelper.btn.BtnNetwork;
import com.ghostchu.peerbanhelper.databasent.service.MetadataService;
import com.ghostchu.peerbanhelper.util.rule.ModuleMatchCache;
import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class BtnAbilityPeerScoringModelTest {

    private static final File MODEL_FIXTURE = new File("src/test/resources/testdata/ml/model.json.gz");
    private static final File SHA_FIXTURE = new File("src/test/resources/testdata/ml/model.json.gz.sha256");

    @TempDir
    Path tempDir;

    @Test
    void downloadsVerifiesCachesAndHandles204And304AndInvalidPayloads() throws IOException {
        byte[] modelBytes = Files.readAllBytes(MODEL_FIXTURE.toPath());
        String expectedSha = Files.readString(SHA_FIXTURE.toPath(), StandardCharsets.UTF_8).trim().split("\\s+")[0];

        Map<String, String> metadata = new HashMap<>();
        MetadataService metadataDao = mock(MetadataService.class);
        when(metadataDao.get(any())).thenAnswer(inv -> metadata.get(inv.getArgument(0)));
        doAnswer(inv -> {
            metadata.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(metadataDao).set(any(), any());

        BtnNetwork network = mock(BtnNetwork.class);
        when(network.getConfigUrl()).thenReturn("https://sparkle.example/ping/config");
        when(network.getModuleMatchCache()).thenReturn(mock(ModuleMatchCache.class));

        List<Request> seenRequests = new ArrayList<>();
        AtomicReference<ResponseStub> stubRef = new AtomicReference<>(
                new ResponseStub(200, modelBytes, Map.of(
                        "X-BTN-ContentVersion", expectedSha,
                        "X-BTN-Model-SHA256", expectedSha,
                        "ETag", "\"" + expectedSha + "\""
                ))
        );
        OkHttpClient sameOriginClient = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    seenRequests.add(chain.request());
                    ResponseStub s = stubRef.get();
                    Response.Builder rb = new Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(s.code())
                            .message("Test");
                    s.headers().forEach(rb::header);
                    if (s.body() != null) {
                        rb.body(ResponseBody.create(s.body(), null));
                    } else {
                        rb.body(ResponseBody.create(new byte[0], null));
                    }
                    return rb.build();
                }).build();
        when(network.getHttpClient()).thenReturn(sameOriginClient);

        JsonObject cfg = new JsonObject();
        cfg.addProperty("endpoint", "https://sparkle.example/ping/plugins/peerml-scorer/model");
        cfg.addProperty("interval", 60_000L);
        cfg.addProperty("random_initial_delay", 0L);
        cfg.addProperty("pow_captcha", true);
        cfg.addProperty("sha256", expectedSha);

        File cacheFile = tempDir.resolve("btn-peer-scoring-model.json.gz").toFile();
        BtnAbilityPeerScoringModel ability = new BtnAbilityPeerScoringModel(network, metadataDao, cfg, cacheFile, null);

        // 1. 200 downloads, verifies SHA-256, writes disk cache, stores metadata, solves PoW
        ability.updateModelBlocking();
        assertTrue(ability.lastStatus());
        assertNotNull(ability.getActiveModel());
        assertEquals(expectedSha, ability.getActiveModel().getSha256());
        assertTrue(cacheFile.exists());
        assertEquals(expectedSha, metadata.get("btn.ability.peer_scoring_model.cache.version"));
        assertEquals("\"" + expectedSha + "\"", metadata.get("btn.ability.peer_scoring_model.cache.etag"));
        verify(network).gatherAndSolveCaptchaBlocking(any(Request.Builder.class), eq("peer_scoring_model"));

        // 2. 204 keeps active model and sends rev + If-None-Match
        stubRef.set(new ResponseStub(204, new byte[0], Map.of("X-BTN-ContentVersion", expectedSha)));
        ability.updateModelBlocking();
        assertTrue(ability.lastStatus());
        assertEquals(expectedSha, seenRequests.getLast().url().queryParameter("rev"));
        assertEquals("\"" + expectedSha + "\"", seenRequests.getLast().header("If-None-Match"));

        // 3. 304 keeps active model
        stubRef.set(new ResponseStub(304, new byte[0], Map.of("ETag", "\"" + expectedSha + "\"")));
        ability.updateModelBlocking();
        assertTrue(ability.lastStatus());
        assertNotNull(ability.getActiveModel());

        // 4. Corrupted / SHA-256 mismatch keeps previous valid model intact
        stubRef.set(new ResponseStub(200, "corrupted".getBytes(StandardCharsets.UTF_8), Map.of()));
        ability.updateModelBlocking();
        assertFalse(ability.lastStatus());
        assertNotNull(ability.getActiveModel());
        assertEquals(expectedSha, ability.getActiveModel().getSha256());
        assertArrayEquals(modelBytes, Files.readAllBytes(cacheFile.toPath()));

        // 5. Startup cache load recovers model without network
        BtnAbilityPeerScoringModel reloaded = new BtnAbilityPeerScoringModel(network, metadataDao, cfg, cacheFile, null);
        reloaded.loadCacheFile();
        assertNotNull(reloaded.getActiveModel());
        assertEquals(expectedSha, reloaded.getActiveModel().getSha256());
    }

    @Test
    void externalEndpointUsesCredentialFreeClientAndDoesNotAppendRev() throws IOException {
        byte[] modelBytes = Files.readAllBytes(MODEL_FIXTURE.toPath());
        String expectedSha = Files.readString(SHA_FIXTURE.toPath(), StandardCharsets.UTF_8).trim().split("\\s+")[0];

        MetadataService metadataDao = mock(MetadataService.class);
        BtnNetwork network = mock(BtnNetwork.class);
        when(network.getConfigUrl()).thenReturn("https://sparkle.example/ping/config");
        when(network.getModuleMatchCache()).thenReturn(mock(ModuleMatchCache.class));

        // Same-origin client injects BTN headers (must NOT be used for external CDN URL)
        OkHttpClient authClient = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    fail("Authenticated BTN HttpClient must not be used for external URLs");
                    return null;
                }).build();
        when(network.getHttpClient()).thenReturn(authClient);

        List<Request> externalRequests = new ArrayList<>();
        OkHttpClient externalClient = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    externalRequests.add(chain.request());
                    return new Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(ResponseBody.create(modelBytes, null))
                            .build();
                }).build();

        JsonObject cfg = new JsonObject();
        cfg.addProperty("endpoint", "https://cdn.other-domain.example/models/model.json.gz?token=signed123");
        cfg.addProperty("interval", 60_000L);
        cfg.addProperty("random_initial_delay", 0L);
        cfg.addProperty("pow_captcha", true);
        cfg.addProperty("sha256", expectedSha);

        File cacheFile = tempDir.resolve("external-model.json.gz").toFile();
        BtnAbilityPeerScoringModel ability = new BtnAbilityPeerScoringModel(network, metadataDao, cfg, cacheFile, externalClient);
        ability.updateModelBlocking();

        assertTrue(ability.lastStatus());
        assertNotNull(ability.getActiveModel());
        assertEquals(1, externalRequests.size());
        Request sent = externalRequests.getFirst();
        assertNull(sent.header("X-BTN-AppID"));
        assertNull(sent.header("X-BTN-AppSecret"));
        assertNull(sent.header("Authorization"));
        assertNull(sent.url().queryParameter("rev"));
        assertEquals("signed123", sent.url().queryParameter("token"));
        verify(network, never()).gatherAndSolveCaptchaBlocking(any(), any());
    }

    private record ResponseStub(int code, byte[] body, Map<String, String> headers) {
    }
}
