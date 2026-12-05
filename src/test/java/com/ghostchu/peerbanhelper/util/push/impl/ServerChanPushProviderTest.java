package com.ghostchu.peerbanhelper.util.push.impl;

import com.ghostchu.peerbanhelper.alert.AlertLevel;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServerChanPushProviderTest {

    private static final String MAX_KEY = "scx-12345-AbCdEfGhIjKlMnOpQrStUvWx";
    private static final String SC3_KEY = "sctp12345tAbCdEf";
    private static final String TURBO_KEY = "SCT12345TAbCdEf";

    private final HTTPUtil httpUtil = mock(HTTPUtil.class);
    private final List<Request> requests = new ArrayList<>();

    @Test
    void pushRoutesServerChanMaxKeyPreservingCaseAndPayload() throws IOException {
        stubResponse(200, "{\"code\":0,\"message\":\"success\",\"data\":{}}");
        var provider = new ServerChanPushProvider(
                "test-max",
                new ServerChanPushProvider.Config("  " + MAX_KEY + " \n", "9", "openid-1"),
                httpUtil
        );

        assertTrue(provider.push("Alert Title", "Alert **Body**", AlertLevel.WARN));

        assertEquals(1, requests.size());
        Request req = requests.getFirst();
        assertEquals("POST", req.method());
        assertEquals("https://12345.max.ft07.com/" + MAX_KEY + ".send", req.url().toString());
        assertTrue(req.header("Content-Type") != null && req.header("Content-Type").startsWith("application/json"));

        JsonObject payload = readJsonBody(req);
        assertEquals("Alert Title", payload.get("title").getAsString());
        assertEquals("Alert **Body**", payload.get("desp").getAsString());
        assertEquals("Alert Title", payload.get("text").getAsString());
        assertEquals("9", payload.get("channel").getAsString());
        assertEquals("openid-1", payload.get("openid").getAsString());
    }

    @Test
    void pushRoutesServerChan3KeyToPushFt07Domain() throws IOException {
        stubResponse(200, "{\"code\":0,\"message\":\"\",\"data\":{}}");
        var provider = new ServerChanPushProvider(
                "test-sc3",
                new ServerChanPushProvider.Config(" " + SC3_KEY + " ", null, null),
                httpUtil
        );

        assertTrue(provider.push("SC3 Title", "SC3 Body", AlertLevel.INFO));

        assertEquals(1, requests.size());
        Request req = requests.getFirst();
        assertEquals("POST", req.method());
        assertEquals("https://12345.push.ft07.com/send/" + SC3_KEY + ".send", req.url().toString());
        JsonObject payload = readJsonBody(req);
        assertEquals("SC3 Title", payload.get("title").getAsString());
        assertEquals("SC3 Body", payload.get("desp").getAsString());
        assertEquals("SC3 Title", payload.get("text").getAsString());
        assertFalse(payload.has("channel"));
        assertFalse(payload.has("openid"));
    }

    @Test
    void pushRoutesServerChanTurboKeyToSctApiDomain() throws IOException {
        stubResponse(200, "{\"code\":0,\"message\":\"\",\"data\":{}}");
        var provider = new ServerChanPushProvider(
                "test-turbo",
                new ServerChanPushProvider.Config(" " + TURBO_KEY + " ", null, null),
                httpUtil
        );

        assertTrue(provider.push("Turbo Title", "Turbo Body", AlertLevel.INFO));

        assertEquals(1, requests.size());
        Request req = requests.getFirst();
        assertEquals("POST", req.method());
        assertEquals("https://sctapi.ftqq.com/" + TURBO_KEY + ".send", req.url().toString());
    }

    @Test
    void maxKeyAllowsUpToTwentyDigitUid() {
        String key20 = "scx-12345678901234567890-SecretCaseAaZz";
        assertEquals(
                "https://12345678901234567890.max.ft07.com/" + key20 + ".send",
                ServerChanPushProvider.resolveEndpointUrl(key20)
        );
    }

    @Test
    void routingPrefixIsStrictlyCaseSensitive() {
        String upperPrefix = "SCX-12345-AbCdEf";
        assertEquals(
                "https://sctapi.ftqq.com/" + upperPrefix + ".send",
                ServerChanPushProvider.resolveEndpointUrl(upperPrefix)
        );
    }

    @Test
    void nonJsonHttpErrorFallsBackToStatusCodeWithoutKeyLeak() {
        stubResponse(502, "<html>Bad Gateway</html>");
        var provider = new ServerChanPushProvider(
                "http-502",
                new ServerChanPushProvider.Config(MAX_KEY, null, null),
                httpUtil
        );

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> provider.push("Title", "Body", AlertLevel.ERROR)
        );
        assertTrue(ex.getMessage().contains("HTTP 502"));
        assertKeyNotLeaked(ex, MAX_KEY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "scx-0-abc",
            "scx-01-abc",
            "scx-abc-def",
            "scx-1-",
            "scx-1",
            "scx-",
            "scx-123456789012345678901-Secret",
            "  scx-0-abc  "
    })
    void invalidMaxKeysThrowWithoutFallbackOrKeyLeak(String invalidKey) {
        stubResponse(200, "{\"code\":0}");
        var provider = new ServerChanPushProvider(
                "invalid-max",
                new ServerChanPushProvider.Config(invalidKey, null, null),
                httpUtil
        );

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> provider.push("Title", "Body", AlertLevel.INFO)
        );

        assertTrue(requests.isEmpty(), "Invalid scx- key must never fall back to an HTTP request");
        assertKeyNotLeaked(ex, invalidKey.trim());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "sctp",
            "sctpabc",
            "sctp12345",
            "sctp-123tAbc"
    })
    void invalidSc3KeysThrowWithoutFallbackOrKeyLeak(String invalidKey) {
        stubResponse(200, "{\"code\":0}");
        var provider = new ServerChanPushProvider(
                "invalid-sc3",
                new ServerChanPushProvider.Config(invalidKey, null, null),
                httpUtil
        );

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> provider.push("Title", "Body", AlertLevel.INFO)
        );

        assertTrue(requests.isEmpty(), "Invalid sctp key must never fall back to an HTTP request");
        assertKeyNotLeaked(ex, invalidKey.trim());
    }

    @Test
    void blankOrNullSendKeyThrowsWithoutHttpCall() {
        stubResponse(200, "{\"code\":0}");
        for (String blank : new String[]{null, "", "   "}) {
            var provider = new ServerChanPushProvider(
                    "blank",
                    new ServerChanPushProvider.Config(blank, null, null),
                    httpUtil
            );
            assertThrows(IllegalArgumentException.class, () -> provider.push("Title", "Body", AlertLevel.INFO));
        }
        assertTrue(requests.isEmpty());
    }

    @Test
    void httpErrorThrowsWithoutLeakingSendKey() {
        stubResponse(400, "{\"code\":40001,\"message\":\"bad request\"}");
        var provider = new ServerChanPushProvider(
                "http-err",
                new ServerChanPushProvider.Config(MAX_KEY, null, null),
                httpUtil
        );

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> provider.push("Title", "Body", AlertLevel.ERROR)
        );
        assertKeyNotLeaked(ex, MAX_KEY);
    }

    @Test
    void yamlAndJsonRoundTripPreservesMaxSendKeyCase() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("sendkey", MAX_KEY);
        yaml.set("channel", "");
        yaml.set("openid", "");

        var fromYaml = ServerChanPushProvider.loadFromYaml("scmax", yaml, httpUtil);
        assertEquals(MAX_KEY, fromYaml.saveYaml().getString("sendkey"));
        assertEquals(MAX_KEY, fromYaml.saveJson().get("sendKey").getAsString());

        var fromJson = ServerChanPushProvider.loadFromJson("scmax", fromYaml.saveJson(), httpUtil);
        assertEquals(MAX_KEY, fromJson.saveJson().get("sendKey").getAsString());
    }

    private void stubResponse(int code, String json) {
        when(httpUtil.newBuilder()).thenAnswer(invocation -> new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    requests.add(chain.request());
                    return new Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(code)
                            .message(code >= 200 && code < 300 ? "OK" : "Error")
                            .body(ResponseBody.create(json, MediaType.parse("application/json")))
                            .build();
                }));
    }

    private static JsonObject readJsonBody(Request request) throws IOException {
        Buffer buffer = new Buffer();
        request.body().writeTo(buffer);
        return JsonParser.parseString(buffer.readUtf8()).getAsJsonObject();
    }

    private static void assertKeyNotLeaked(Throwable ex, String rawKey) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur.getMessage() != null) {
                assertFalse(cur.getMessage().contains(rawKey), "Exception message must not leak raw SendKey");
                assertFalse(cur.getMessage().contains(".send"), "Exception message must not leak endpoint URL");
            }
        }
    }
}
