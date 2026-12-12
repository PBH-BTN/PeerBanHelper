package com.ghostchu.peerbanhelper.web.openapi;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.FeatureModule;
import com.ghostchu.peerbanhelper.module.ModuleManagerImpl;
import com.ghostchu.peerbanhelper.module.impl.monitor.SwarmTrackingModule;
import com.ghostchu.peerbanhelper.module.impl.rule.*;
import com.ghostchu.peerbanhelper.module.impl.webapi.*;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.rule.ModuleMatchCache;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.javalin.Javalin;
import io.javalin.security.Roles;

import org.bspfsystems.yamlconfiguration.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

class OpenApiCoverageTest {
    @Test
    void everyBuiltInRouteHasInlineOrMethodDocumentation() throws Exception {
        var registration =
                Pattern.compile(
                        "\\.(?:get|post|put|patch|delete|sse)\\(\\s*\"/(?:api/|blocklist/|openapi\\.)");
        int count = 0;
        try (var sources = Files.walk(Path.of("src/main/java/com/ghostchu/peerbanhelper"))) {
            for (var path :
                    sources.filter(
                                    p ->
                                            p.toString().endsWith(".java")
                                                    || p.toString().endsWith(".kt"))
                            .toList()) {
                String source = Files.readString(path).replaceAll("(?m)^\\s*//.*$", "");
                var matches = registration.matcher(source);
                while (matches.find()) {
                    int lineStart = source.lastIndexOf('\n', matches.start()) + 1;
                    if (source.substring(lineStart, matches.start()).contains("//")) continue;
                    String call = balancedCall(source, source.indexOf('(', matches.start()));
                    if (call.contains("ApiDoc.")) {
                        assertTrue(
                                call.contains(".tag("), path + " has an ungrouped route: " + call);
                    } else {
                        var reference = Pattern.compile("this::(\\w+)").matcher(call);
                        assertTrue(reference.find(), path + " has an undocumented route: " + call);
                        var packageName = Pattern.compile("package ([\\w.]+)").matcher(source);
                        assertTrue(packageName.find());
                        var owner =
                                Class.forName(
                                        packageName.group(1)
                                                + "."
                                                + path.getFileName()
                                                        .toString()
                                                        .replace(".java", ""));
                        var method =
                                java.util.Arrays.stream(owner.getDeclaredMethods())
                                        .filter(
                                                candidate ->
                                                        candidate
                                                                .getName()
                                                                .equals(reference.group(1)))
                                        .filter(
                                                candidate ->
                                                        candidate.getParameterCount() == 1
                                                                && (candidate.getParameterTypes()[0]
                                                                                == io.javalin.http
                                                                                        .Context
                                                                                        .class
                                                                        || candidate
                                                                                        .getParameterTypes()[
                                                                                        0]
                                                                                == io.javalin.http
                                                                                        .sse
                                                                                        .SseClient
                                                                                        .class))
                                        .filter(
                                                candidate ->
                                                        candidate.isAnnotationPresent(
                                                                ApiOperation.class))
                                        .findFirst()
                                        .orElseThrow(
                                                () ->
                                                        new AssertionError(
                                                                "Missing @ApiOperation: " + call));
                        assertFalse(ApiAnnotations.read(method).options().tag().isBlank());
                    }
                    count++;
                }
            }
        }
        assertTrue(count >= 130, "Route inventory unexpectedly shrank: " + count);
    }

    @Test
    void realControllerRegistrationsGenerateResolvableContractsAndPreserveRoles() throws Exception {
        var app = Javalin.create();
        var container = mock(JavalinWebContainer.class);
        when(container.documentedRoutes()).thenReturn(new DocumentedRoutes(app.unsafe.routes));
        when(container.routes()).thenReturn(app.unsafe.routes);
        // Invoke actual registrations while replacing lifecycle dependencies; never run endpoint
        // handlers.
        List<Class<? extends FeatureModule>> controllers =
                List.of(
                        PBHAlertController.class,
                        PBHAuthenticateController.class,
                        PBHAutoStunController.class,
                        PBHBanController.class,
                        PBHBtnController.class,
                        PBHChartController.class,
                        PBHDownloaderController.class,
                        PBHEasterEggController.class,
                        PBHGeneralController.class,
                        PBHLabController.class,
                        PBHMetadataController.class,
                        PBHMetricsController.class,
                        PBHOOBEController.class,
                        PBHPeerController.class,
                        PBHPluginController.class,
                        PBHPlusController.class,
                        PBHPushController.class,
                        PBHTorrentController.class,
                        PBHUtilitiesController.class,
                        BlockListController.class,
                        PBHLogsController.class,
                        PBHBackgroundTaskController.class,
                        RuleSubController.class,
                        SwarmTrackingModule.class,
                        AutoRangeBan.class,
                        ClientNameBlacklist.class,
                        PeerIdBlacklist.class,
                        PTRBlacklist.class,
                        MultiDialingBlocker.class,
                        ProgressCheatBlocker.class,
                        IPBlackList.class,
                        ExpressionRule.class);
        try (var main = mockStatic(Main.class, RETURNS_DEEP_STUBS);
                var common = mockStatic(CommonUtil.class, RETURNS_DEEP_STUBS)) {
            for (var controller : controllers) {
                var module =
                        mock(
                                controller,
                                invocation ->
                                        switch (invocation.getMethod().getName()) {
                                            case "onEnable", "getConfigName" ->
                                                    invocation.callRealMethod();
                                            default -> RETURNS_DEFAULTS.answer(invocation);
                                        });
                if (module instanceof AbstractFeatureModule feature) {
                    var config = new MemoryConfiguration();
                    config.set("cache-lifespan", 60);
                    config.set("keep-hunting-time", 60);
                    doReturn(config).when(feature).getConfig();
                }
                if (module instanceof AbstractRuleFeatureModule rule) {
                    doReturn(mock(ModuleMatchCache.class)).when(rule).getCache();
                }
                for (var field : controller.getDeclaredFields()) {
                    if (field.getType() == JavalinWebContainer.class) {
                        field.setAccessible(true);
                        field.set(module, container);
                    } else if (field.isAnnotationPresent(
                            org.springframework.beans.factory.annotation.Autowired.class)) {
                        field.setAccessible(true);
                        field.set(module, mock(field.getType()));
                    }
                    if (field.getType() == ModuleManagerImpl.class) {
                        field.setAccessible(true);
                        var manager = mock(ModuleManagerImpl.class);
                        var subscription = mock(IPBlackRuleList.class);
                        when(subscription.getConfigName()).thenReturn("ip-address-blocker-rules");
                        when(manager.getModules()).thenReturn(List.of(subscription));
                        field.set(module, manager);
                    }
                }
                module.onEnable();
            }
        }
        var endpoints = app.unsafe.internalRouter.allHttpHandlers();
        var document = OpenApiDocument.generate(endpoints);
        var paths = document.getAsJsonObject("paths");
        int operations =
                paths.entrySet().stream()
                        .mapToInt(path -> path.getValue().getAsJsonObject().size())
                        .sum();
        assertEquals(endpoints.size(), operations);
        assertTrue(operations >= 130);
        var operationIds = new HashSet<String>();
        var lifecycleRoutes = new HashSet<>(List.of("/api/general/restart", "/api/general/shutdown"));
        for (var parsed : endpoints) {
            var endpoint = parsed.endpoint;
            var operation =
                    paths.getAsJsonObject(endpoint.path)
                            .getAsJsonObject(
                                    endpoint.method.name().toLowerCase(java.util.Locale.ROOT));
            assertTrue(operationIds.add(operation.get("operationId").getAsString()));
            assertFalse(operation.getAsJsonArray("tags").isEmpty());
            var roles = endpoint.metadata(Roles.class).getRoles();
            if (lifecycleRoutes.remove(endpoint.path)) {
                assertEquals("POST", endpoint.method.name());
                assertEquals(java.util.Set.of(Role.USER_WRITE), roles);
                assertTrue(operation.getAsJsonObject("responses").keySet()
                        .containsAll(List.of("202", "409", "501")));
                var data = operation.getAsJsonObject("responses").getAsJsonObject("202")
                        .getAsJsonObject("content").getAsJsonObject("application/json")
                        .getAsJsonObject("schema").getAsJsonObject("properties").getAsJsonObject("data");
                assertEquals("uuid", data.get("format").getAsString());
            }
            assertEquals(
                    !roles.isEmpty() && !roles.contains(Role.ANYONE),
                    operation.has("security"),
                    endpoint.path);
            assertEquals(
                    roles.contains(Role.PBH_PLUS),
                    operation.getAsJsonObject("responses").has("402"),
                    endpoint.path);
        }
        assertTrue(lifecycleRoutes.isEmpty(), "Missing lifecycle routes: " + lifecycleRoutes);
        assertReferencesResolve(document, document);
        var comments = paths.getAsJsonObject("/api/peer/btnComments").getAsJsonObject("get");
        assertTrue(
                comments.getAsJsonObject("responses")
                        .getAsJsonObject("429")
                        .get("description")
                        .getAsString()
                        .contains("Upstream"));
        assertFalse(paths.getAsJsonObject("/blocklist/ip").getAsJsonObject("get").has("security"));
        assertEquals(
                "text/plain",
                paths.getAsJsonObject("/blocklist/ip")
                        .getAsJsonObject("get")
                        .getAsJsonObject("responses")
                        .getAsJsonObject("200")
                        .getAsJsonObject("content")
                        .keySet()
                        .iterator()
                        .next());
        var dump = paths.getAsJsonObject("/api/general/stacktrace").getAsJsonObject("get");
        assertEquals(
                java.util.Set.of("text/plain", "application/json"),
                dump.getAsJsonObject("responses")
                        .getAsJsonObject("200")
                        .getAsJsonObject("content")
                        .keySet());
        var delete = paths.getAsJsonObject("/api/bans").getAsJsonObject("delete");
        assertEquals(
                "array",
                delete.getAsJsonObject("requestBody")
                        .getAsJsonObject("content")
                        .getAsJsonObject("application/json")
                        .getAsJsonObject("schema")
                        .get("type")
                        .getAsString());
        // Keep an inspectable artifact of contracts generated from real registration sites.
        Files.createDirectories(Path.of("build/openapi"));
        Files.writeString(
                Path.of("build/openapi/controllers.json"),
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(document));
        Files.writeString(Path.of("build/openapi/controllers.html"), OpenApiHtml.render(document));
    }

    private static void assertReferencesResolve(JsonObject document, JsonElement value) {
        if (value.isJsonArray()) {
            value.getAsJsonArray().forEach(item -> assertReferencesResolve(document, item));
        } else if (value.isJsonObject()) {
            var object = value.getAsJsonObject();
            if (object.has("$ref")) {
                String reference = object.get("$ref").getAsString();
                assertTrue(reference.startsWith("#/"), reference);
                JsonElement target = document;
                for (String part : reference.substring(2).split("/")) {
                    target =
                            target.getAsJsonObject()
                                    .get(part.replace("~1", "/").replace("~0", "~"));
                    assertNotNull(target, reference);
                }
            }
            object.entrySet().forEach(entry -> assertReferencesResolve(document, entry.getValue()));
        }
    }

    private static String balancedCall(String source, int start) {
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (quoted) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') quoted = false;
            } else if (c == '"') quoted = true;
            else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return source.substring(start, i + 1);
        }
        throw new AssertionError("Unbalanced registration at " + start);
    }
}
