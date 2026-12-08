package com.ghostchu.peerbanhelper.configuration.pf4j;

import com.ghostchu.peerbanhelper.DownloaderServerImpl;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.PeerBanHelper;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.banpipeline.data.CheckResultBatch;
import com.ghostchu.peerbanhelper.banpipeline.data.FetchedPeersBatch;
import com.ghostchu.peerbanhelper.banpipeline.organ.RunCheckModuleOrgan;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.configuration.pf4j.fixture.TimerModule;
import com.ghostchu.peerbanhelper.databasent.DatabaseDriver;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderManager;
import com.ghostchu.peerbanhelper.module.*;
import com.ghostchu.peerbanhelper.module.impl.webapi.PBHPluginController;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.rule.ModuleMatchCache;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import inet.ipaddr.format.util.DualIPv4v6Tries;
import com.google.gson.JsonParser;
import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import io.javalin.json.JsonMapper;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.pf4j.PluginState;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PluginLifecycleTest {
    private static final String DEMO = "demo-client-rule";
    @TempDir Path plugins;
    private final AnnotationConfigApplicationContext host = new AnnotationConfigApplicationContext();
    private PBHSpringPluginManager manager;
    private ModuleManagerImpl modules;

    @BeforeEach
    void setUp() throws IOException {
        Files.copy(Path.of(System.getProperty("pbh.test.demoJar")), plugins.resolve("demo.jar"));
        host.getBeanFactory().registerSingleton("server", mock(PeerBanHelper.class));
        host.getBeanFactory().registerSingleton("web", mock(JavalinWebContainer.class));
        host.getBeanFactory().registerSingleton("cache", mock(ModuleMatchCache.class));
        host.registerBean(ModuleManagerImpl.class, () -> spy(new ModuleManagerImpl()));
        host.registerBean(PBHSpringPluginManager.class,
                () -> new PBHSpringPluginManager(plugins, System.getProperty("pbh.test.hostVersion"),
                        host.getBean(ModuleManagerImpl.class)));
        host.refresh();
        manager = host.getBean(PBHSpringPluginManager.class);
        modules = host.getBean(ModuleManagerImpl.class);
        assertTrue(manager.getPlugins().isEmpty(), "Refreshing Spring must not execute plugins");
    }

    @AfterEach
    void close() {
        if (manager != null) {
            manager.stopPlugins();
            for (var plugin : manager.getPlugins()) manager.unloadPlugin(plugin.getPluginId());
        }
        host.close();
    }

    @Test
    void packagedRuleExecutesAndOldSnapshotsStayRetired() {
        manager.loadPlugins();
        manager.startPlugins();
        assertEquals(PluginState.STARTED, manager.getPlugin(DEMO).getPluginState());
        var invocation = modules.getInvocations(RuleFeatureModule.class).getFirst();
        var peer = mock(Peer.class);
        when(peer.getClientName()).thenReturn("PeerBanHelper-Demo/1.0", "ordinary-client", null);
        var result = new AtomicReference<CheckResult>();
        invocation.invoke(rule -> result.set(rule.shouldBanPeer(null, peer, null, null)));
        assertEquals(PeerAction.BAN, result.get().action());
        assertEquals(60_000, result.get().duration());
        assertSame(manager.getPluginClassLoader(DEMO), result.get().moduleContext().getClassLoader());
        for (int i = 0; i < 2; i++) {
            invocation.invoke(rule -> result.set(rule.shouldBanPeer(null, peer, null, null)));
            assertEquals(PeerAction.NO_ACTION, result.get().action());
        }
        assertSame(invocation.module(), manager.getExtensions(RuleFeatureModule.class, DEMO).getFirst());
        assertTrue(host.getBeansOfType(RuleFeatureModule.class).isEmpty());
        assertEquals(PluginState.STOPPED, manager.stopPlugin(DEMO));
        assertTrue(modules.getModules().isEmpty());
        manager.startPlugin(DEMO);
        manager.startPlugin(DEMO);
        assertEquals(1, modules.getModules().size());
        assertNotSame(invocation.module(), modules.getModules().getFirst());
        invocation.invoke(rule -> fail("A queued callback survived restart"));
        assertTrue(manager.unloadPlugin(DEMO));
        assertTrue(modules.getModules().isEmpty());
    }

    @Test
    void packagedStatusRouteFollowsRuleActivation() throws Exception {
        var web = host.getBean(JavalinWebContainer.class);
        when(web.reqLocale(any(Context.class))).thenReturn("en_us");
        var app = Javalin.create(config -> config.jsonMapper(new JsonMapper() {
            @Override
            public String toJsonString(Object value, Type type) {
                return com.ghostchu.peerbanhelper.util.json.JsonUtil.standard().toJson(value, type);
            }
        }));
        try (var client = HttpClient.newHttpClient()) {
            when(web.routes()).thenReturn(app.unsafe.routes);
            when(web.documentedRoutes()).thenReturn(new com.ghostchu.peerbanhelper.web.openapi.DocumentedRoutes(app.unsafe.routes));
            new DirectFieldAccessor(web).setPropertyValue("token", "demo");
            when(web.isContextAuthorized(any())).thenCallRealMethod();
            app.unsafe.routes.beforeMatched(ctx -> {
                if (ctx.routeRoles().contains(Role.USER_READ)
                        && web.isContextAuthorized(ctx) != JavalinWebContainer.TokenAuthResult.SUCCESS) {
                    throw new io.javalin.http.UnauthorizedResponse();
                }
            });
            host.getAutowireCapableBeanFactory().createBean(PBHPluginController.class).onEnable();
            app.start("127.0.0.1", 0);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port()
                    + "/api/plugins/demo-client-rule/routes/status"));
            manager.loadPlugins();
            manager.startPlugins();
            var body = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(request.build(), body).statusCode());
            var authorized = request.header("Authorization", "Bearer demo").build();
            var peer = mock(Peer.class);
            when(peer.getClientName()).thenReturn("PeerBanHelper-Demo/1.0");
            modules.getInvocations(RuleFeatureModule.class).getFirst()
                    .invoke(rule -> rule.shouldBanPeer(null, peer, null, null));
            var response = client.send(authorized, body);
            assertEquals(200, response.statusCode(), response.body());
            var status = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("data");
            assertEquals(DEMO, status.get("pluginId").getAsString());
            assertEquals("1.0.0", status.get("version").getAsString());
            assertEquals("en_us", status.get("locale").getAsString());
            assertEquals(1, status.get("matches").getAsLong());
            manager.stopPlugin(DEMO);
            assertEquals(404, client.send(authorized, body).statusCode());
            manager.startPlugin(DEMO);
            var restarted = client.send(authorized, body);
            assertEquals(200, restarted.statusCode());
            assertEquals(0, JsonParser.parseString(restarted.body()).getAsJsonObject()
                    .getAsJsonObject("data").get("matches").getAsLong());
            assertTrue(manager.unloadPlugin(DEMO));
            assertEquals(404, client.send(authorized, body).statusCode());
        } finally {
            app.stop();
        }
    }

    @Test
    void firstPeerBatchRunsTheInstalledRule() throws Exception {
        manager.loadPlugins();
        manager.startPlugins();
        var server = mock(DownloaderServerImpl.class);
        when(server.getIgnoreAddresses()).thenReturn(new DualIPv4v6Tries());
        var peer = mock(Peer.class);
        when(peer.getClientName()).thenReturn("PeerBanHelper-Demo/1.0");
        var address = mock(PeerAddress.class);
        when(address.getAddress()).thenReturn(new IPAddressString("192.0.2.1").getAddress());
        when(peer.getPeerAddress()).thenReturn(address);
        var batch = new FetchedPeersBatch(mock(Downloader.class), mock(Torrent.class), List.of(peer));
        var organ = new RunCheckModuleOrgan(Runnable::run, Runnable::run, null, null,
                5, TimeUnit.SECONDS, modules, mock(AlertManager.class), server);
        try {
            var result = new CompletableFuture<CheckResultBatch>();
            organ.digest(batch, result::complete, new PipelineTask<>(null, organ, "first batch"));
            assertEquals(PeerAction.BAN, result.get(5, TimeUnit.SECONDS).checkResult().action());
        } finally {
            organ.endSession();
        }
    }

    @Test
    void registrationFailureRollsBackAndCanBeRetried() {
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("failure after module enable");
        }).doCallRealMethod().when(modules).register(any(FeatureModule.class), anyString());
        manager.loadPlugins();
        assertEquals(PluginState.FAILED, manager.startPlugin(DEMO));
        assertEquals("failure after module enable", manager.getPlugin(DEMO).getFailedException().getMessage());
        assertTrue(modules.getModules().isEmpty());
        assertTrue(manager.getStartedPlugins().isEmpty());
        assertEquals(PluginState.STARTED, manager.startPlugin(DEMO));
        assertEquals(1, modules.getModules().size());
    }

    @Test
    void stoppingWaitsForAnInFlightRule() throws Exception {
        manager.loadPlugins();
        manager.startPlugins();
        var invocation = modules.getInvocations(RuleFeatureModule.class).getFirst();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var call = executor.submit(() -> invocation.invoke(rule -> {
                entered.countDown();
                try {
                    assertTrue(finish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var stop = executor.submit(() -> manager.stopPlugin(DEMO));
            try {
                assertThrows(java.util.concurrent.TimeoutException.class, () -> stop.get(100, TimeUnit.MILLISECONDS));
            } finally {
                finish.countDown();
            }
            call.get(5, TimeUnit.SECONDS);
            assertEquals(PluginState.STOPPED, stop.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void timedOutStopLeavesRulesCallableAndCanBeRetried() throws Exception {
        manager.loadPlugins();
        manager.startPlugins();
        var invocation = modules.getInvocations(RuleFeatureModule.class).getFirst();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var call = executor.submit(() -> invocation.invoke(rule -> {
                entered.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(org.pf4j.PluginRuntimeException.class, () -> manager.stopPlugin(DEMO));
                assertEquals(PluginState.STARTED, manager.getPlugin(DEMO).getPluginState());
                var resumed = new CountDownLatch(1);
                modules.getInvocations(RuleFeatureModule.class).getFirst().invoke(rule -> resumed.countDown());
                assertEquals(0, resumed.getCount());
            } finally {
                finish.countDown();
            }
            call.get(5, TimeUnit.SECONDS);
            assertEquals(PluginState.STOPPED, manager.stopPlugin(DEMO));
        }
    }

    @Test
    void brokenPluginsDoNotPreventHealthyRulesFromStarting() throws IOException {
        descriptor("missing", "plugin.dependencies", "absent");
        descriptor("cycle-a", "plugin.dependencies", "cycle-b");
        descriptor("cycle-b", "plugin.dependencies", "cycle-a");
        descriptor("future", "plugin.requires", ">=100.0.0");
        descriptor("broken", "plugin.class", "missing.Entry");
        descriptor("dependent", "plugin.dependencies", "broken");
        manager.loadPlugins();
        manager.startPlugins();
        assertEquals(PluginState.STARTED, manager.getPlugin(DEMO).getPluginState());
        assertEquals(PluginState.DISABLED, manager.getPlugin("future").getPluginState());
        for (String id : new String[]{"missing", "broken", "dependent", "cycle-a", "cycle-b"}) {
            assertNotEquals(PluginState.STARTED, manager.getPlugin(id).getPluginState(), id);
            assertNotNull(manager.getPlugin(id).getFailedException(), id);
        }
        descriptor("absent", "plugin.description", "Newly installed dependency");
        manager.loadPlugin(plugins.resolve("absent.jar"));
        assertEquals(PluginState.STARTED, manager.startPlugin("missing"));
    }

    @Test
    void loadResponseReportsDescriptorFailureForRequestedFilename() throws Exception {
        descriptor("missing", "plugin.dependencies", "absent");
        var web = host.getBean(JavalinWebContainer.class);
        var routes = mock(RoutesConfig.class, RETURNS_SELF);
        when(web.routes()).thenReturn(routes);
        when(web.documentedRoutes()).thenReturn(new com.ghostchu.peerbanhelper.web.openapi.DocumentedRoutes(routes));
        host.getAutowireCapableBeanFactory().createBean(PBHPluginController.class).onEnable();
        var endpoints = ArgumentCaptor.forClass(io.javalin.router.Endpoint.class);
        verify(routes, times(3)).addEndpoint(endpoints.capture());
        var handler = endpoints.getAllValues().stream()
                .filter(endpoint -> endpoint.path.equals("/api/plugins/operate"))
                .findFirst().orElseThrow().handler;
        var ctx = mock(Context.class);
        when(ctx.bodyAsClass(PBHPluginController.OperatePluginDTO.class))
                .thenReturn(new PBHPluginController.OperatePluginDTO("load", List.of("missing.jar")));
        try (var main = mockStatic(Main.class, CALLS_REAL_METHODS)) {
            main.when(Main::getPluginDirectory).thenReturn(plugins.toFile());
            handler.handle(ctx);
        }
        var response = ArgumentCaptor.forClass(StdResp.class);
        verify(ctx).json(response.capture());
        var row = (PBHPluginController.PluginOperateResultDTO) ((List<?>) response.getValue().data()).getFirst();
        assertEquals("missing.jar", row.getPluginId());
        assertEquals("missing", row.getValue());
        assertTrue(row.getMessage().contains("Unresolved dependencies for missing"));
    }

    @Test
    void incompatibleOptionalDependencyIsSkipped() throws IOException {
        descriptor("base", "plugin.dependencies", "optional?@>=2.0.0");
        descriptor("optional", "plugin.description", "Installed version is 1.0.0");
        manager.loadPlugins();
        assertEquals(PluginState.STARTED, manager.startPlugin("base"));
        assertFalse(manager.getPlugin("optional").getPluginState().isStarted());
    }

    @Test
    void failedCleanupBlocksRestartAndUnloadUntilRetrySucceeds() {
        manager.loadPlugins();
        var entry = mock(org.pf4j.Plugin.class);
        var wrapper = manager.getPlugin(DEMO);
        wrapper.setPluginFactory(ignored -> entry);
        assertEquals(PluginState.STARTED, manager.startPlugin(DEMO));
        doThrow(new IllegalStateException("busy")).doThrow(new IllegalStateException("still busy"))
                .doNothing().when(entry).stop();
        assertEquals(PluginState.FAILED, manager.stopPlugin(DEMO));
        assertEquals(PluginState.FAILED, manager.startPlugin(DEMO));
        assertFalse(manager.unloadPlugin(DEMO));
        assertEquals(PluginState.STOPPED, manager.stopPlugin(DEMO));
        assertTrue(manager.unloadPlugin(DEMO));
        verify(modules).removePluginModules(wrapper.getPluginClassLoader());
        verify(entry, times(3)).stop();
    }

    @Test
    void optionalDependencyCanRequireThePluginBeingStarted() throws IOException {
        descriptor("base", "plugin.dependencies", "downstream?,ordinary?");
        descriptor("downstream", "plugin.dependencies", "middle");
        descriptor("middle", "plugin.dependencies", "base");
        descriptor("ordinary", "plugin.description", "Independent optional dependency");
        manager.loadPlugins();
        assertEquals(PluginState.STARTED, manager.startPlugin("base"));
        var order = manager.getStartedPlugins().stream().map(p -> p.getPluginId()).toList();
        assertEquals(List.of("ordinary", "base", "middle", "downstream"), order);
        manager.stopPlugins();
        manager.startPlugins();
        for (String id : order) {
            assertEquals(PluginState.STARTED, manager.getPlugin(id).getPluginState(), id);
            assertNull(manager.getPlugin(id).getFailedException());
        }
    }

    @Test
    void earlyTimersRunAfterActivationAndStopWaitsForThem() throws Exception {
        var entered = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var timers = new ConcurrentHashMap<String, ScheduledFuture<?>>();
        loadTimerPlugin((stage, future) -> {
            if (future != null) {
                timers.put(stage, future);
                return;
            }
            entered.countDown();
            if (!stage.equals("constructor")) return;
            try {
                assertTrue(release.await(15, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        doAnswer(call -> {
            call.callRealMethod();
            assertEquals(3, timers.size());
            assertThrows(TimeoutException.class, () -> timers.get("enable").get(100, TimeUnit.MILLISECONDS));
            assertEquals(3, entered.getCount(), "A startup timer ran before activation");
            return null;
        }).when(modules).register(any(FeatureModule.class), anyString());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertEquals(PluginState.STARTED, manager.startPlugin("timer"));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS), "Zero-delay timers lost their first run");
                var stop = executor.submit(() -> manager.stopPlugin("timer"));
                assertThrows(TimeoutException.class, () -> stop.get(100, TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals(PluginState.STOPPED, stop.get(5, TimeUnit.SECONDS));
                assertTrue(timers.values().stream().allMatch(ScheduledFuture::isCancelled));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void shutdownKeepsBusyPluginAndClosesHostResources() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        loadTimerPlugin((stage, future) -> {
            if (future == null && stage.equals("constructor")) {
                entered.countDown();
                try {
                    assertTrue(release.await(30, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        });
        manager.loadPlugin(plugins.resolve("demo.jar"));
        manager.startPlugins();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var timerModule = (AbstractFeatureModule) modules.getModules().stream()
                    .filter(module -> module.getName().equals("timer")).findFirst().orElseThrow();
            var server = mock(PeerBanHelper.class, CALLS_REAL_METHODS);
            var fields = new DirectFieldAccessor(server);
            var downloaders = mock(DownloaderManager.class);
            var database = mock(DatabaseDriver.class);
            var ipdb = mock(IPDBManager.class);
            fields.setPropertyValue("downloaderServer", mock(DownloaderServerImpl.class));
            fields.setPropertyValue("pluginManager", manager);
            fields.setPropertyValue("moduleManager", modules);
            fields.setPropertyValue("downloaderManager", downloaders);
            fields.setPropertyValue("databaseDriver", database);
            fields.setPropertyValue("iPDBManager", ipdb);
            var scheduler = mock(ScheduledExecutorService.class);
            try (var common = mockStatic(CommonUtil.class)) {
                common.when(CommonUtil::getScheduler).thenReturn(scheduler);
                server.shutdown();
            }
            verify(scheduler).shutdown();
            verify(downloaders).close();
            verify(database).close();
            verify(ipdb).close();
            assertNull(manager.getPlugin(DEMO));
            assertEquals(PluginState.STARTED, manager.getPlugin("timer").getPluginState());
            assertTrue(timerModule.isRegister());
        } finally {
            release.countDown();
        }
        assertTrue(manager.unloadPlugin("timer"));
    }

    @Test
    void registrationFailureCancelsConstructorTimer() throws IOException {
        var timers = new ConcurrentHashMap<String, ScheduledFuture<?>>();
        loadTimerPlugin(timers::put);
        doThrow(new IllegalStateException("before binding")).when(modules).register(any(FeatureModule.class), anyString());
        assertEquals(PluginState.FAILED, manager.startPlugin("timer"));
        assertTrue(timers.get("constructor").isCancelled());
        assertTrue(timers.get("postConstruct").isCancelled());
    }

    private void loadTimerPlugin(BiConsumer<String, ScheduledFuture<?>> observer) throws IOException {
        host.getBeanFactory().registerSingleton("timerObserver", observer);
        var path = plugins.resolve("timer.jar");
        var name = TimerModule.class.getName();
        var resource = name.replace('.', '/') + ".class";
        try (var jar = new JarOutputStream(Files.newOutputStream(path));
             var bytes = TimerModule.class.getClassLoader().getResourceAsStream(resource)) {
            jar.putNextEntry(new JarEntry(resource));
            bytes.transferTo(jar);
            jar.putNextEntry(new JarEntry("META-INF/extensions.idx"));
            jar.write(name.getBytes(StandardCharsets.UTF_8));
            jar.putNextEntry(new JarEntry("plugin.properties"));
            jar.write("plugin.id=timer\nplugin.version=1.0.0\n".getBytes(StandardCharsets.UTF_8));
        }
        manager.loadPlugin(path);
    }

    private void descriptor(String id, String key, String value) throws IOException {
        var props = new Properties();
        props.setProperty("plugin.id", id);
        props.setProperty("plugin.version", "1.0.0");
        props.setProperty(key, value);
        try (var jar = new JarOutputStream(Files.newOutputStream(plugins.resolve(id + ".jar")))) {
            jar.putNextEntry(new JarEntry("plugin.properties"));
            props.store(jar, null);
        }
    }
}
