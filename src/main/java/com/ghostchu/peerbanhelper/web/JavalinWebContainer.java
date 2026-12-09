package com.ghostchu.peerbanhelper.web;

import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;

import com.formdev.flatlaf.util.StringUtils;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.pbhplus.LicenseManager;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TextManager;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.SharedObject;
import com.ghostchu.peerbanhelper.util.WebUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.web.exception.*;
import com.ghostchu.peerbanhelper.web.openapi.DocumentedRoutes;
import com.ghostchu.peerbanhelper.web.openapi.OpenApiDocument;
import com.ghostchu.peerbanhelper.web.openapi.OpenApiHtml;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import inet.ipaddr.IPAddress;
import io.javalin.Javalin;
import io.javalin.compression.CompressionStrategy;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpStatus;
import io.javalin.http.UnauthorizedResponse;
import io.javalin.http.staticfiles.JavalinStaticResourceHandler;
import io.javalin.http.staticfiles.Location;
import io.javalin.json.JsonMapper;
import io.javalin.plugin.bundled.CorsPluginConfig;
import io.javalin.router.EndpointNotFound;
import io.sentry.Sentry;
import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.slf4j.event.Level;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;
import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
public final class JavalinWebContainer implements Reloadable {
    @Getter
    private Javalin javalin;
    @Setter
    private LicenseManager licenseManager;
    @Setter
    @Getter
    private String token;
    private final Cache<@NotNull IPAddress, @NotNull AtomicInteger> FAIL2BAN = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMillis(ExternalSwitch.parseInt("pbh.web.fail2ban.timeout", 900000)))
            .build();
    private final Cache<@NotNull IPAddress, @NotNull Long> LOGIN_SESSION_TIMETABLE = CacheBuilder.newBuilder().maximumSize(50).build();
    private static final String[] blockUserAgent = new String[]{"censys", "shodan", "zoomeye", "threatbook", "fofa", "zmap", "nmap", "archive"};
    @Getter
    private volatile boolean started;
    private volatile boolean apiReady;
    private boolean webuiAnalyticsEnabled;
    private final AtomicReference<Handler> spaHandler = new AtomicReference<>(new EarlyStartupHandler());
    private final JsonMapper gsonMapper = new JsonMapper() {
        @Override
        public @NotNull String toJsonString(@NotNull Object obj, @NotNull Type type) {
            return JsonUtil.standard().toJson(obj, type);
        }

        @Override
        public <T> @NotNull T fromJsonString(@NotNull String json, @NotNull Type targetType) {
            return JsonUtil.standard().fromJson(json, targetType);
        }
    };

    public JavalinWebContainer() {
        reloadConfig();
        Main.getReloadManager().register(this);
    }

    public void setupJavalin() {
        apiReady = false;
        this.javalin = Javalin.create(c -> {
            c.http.compressionStrategy = CompressionStrategy.GZIP;
            c.startup.showJavalinBanner = false;
            c.jsonMapper(gsonMapper);
            c.concurrency.useVirtualThreads = true;
            c.startup.startupWatcherEnabled = false;
            if (Main.getMainConfig().getBoolean("server.allow-cors")
                    || ExternalSwitch.parse("pbh.allowCors") != null
            ) {
                c.bundledPlugins.enableCors(cors -> cors.addRule(CorsPluginConfig.CorsRule::anyHost));
            }
            c.resourceHandler(new JavalinStaticResourceHandler());
            if (Main.getMainConfig().getBoolean("server.external-webui", false)) {
                c.staticFiles.add(staticFiles -> {
                    staticFiles.hostedPath = "/";
                    staticFiles.directory = new File(Main.getDataDirectory(), "static").getPath();
                    staticFiles.location = Location.EXTERNAL;
                    staticFiles.precompressMaxSize = -1;
                });
                c.spaRoot.addFile("/", new File(new File(Main.getDataDirectory(), "static"), "index.html").getPath(), Location.EXTERNAL);
            } else {
                c.spaRoot.addHandler("/", ctx -> spaHandler.get().handle(ctx));
                c.staticFiles.add(staticFiles -> {
                    staticFiles.hostedPath = "/";
                    staticFiles.directory = "/static";
                    staticFiles.location = Location.CLASSPATH;
                    staticFiles.precompressMaxSize = -1;
                    staticFiles.skipFileFunction = req -> "/".equals(req.getRequestURI());
                });
            }
        });
        if (Main.getMainConfig().getBoolean("server.enable-openapi", false)) {
            documentedRoutes()
                    .get(
                            "/openapi.json",
                            ctx -> handleOpenApi(ctx, false),
                            Role.USER_READ,
                            ApiDoc.raw(
                                            "Read the OpenAPI 3.1 document",
                                            "application/json",
                                            com.google.gson.JsonObject.class)
                                    .tag("API documentation")
                                    .errors(new ApiDoc.ErrorResponse(503, "API startup is not complete.", true))
                                    .description(
                                            "Includes only HTTP APIs registered in this instance."));
            documentedRoutes()
                    .get(
                            "/openapi.html",
                            ctx -> handleOpenApi(ctx, true),
                            Role.USER_READ,
                            ApiDoc.raw("Open interactive API documentation", "text/html", String.class)
                                    .tag("API documentation")
                                    .errors(new ApiDoc.ErrorResponse(503, "API startup is not complete.", true)));
        }
        this.javalin.unsafe.routes.exception(IPAddressBannedException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.TOO_MANY_REQUESTS);
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_AUTH_BANNED_TOO_FREQ), null));
                })
                .exception(NotLoggedInException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.FORBIDDEN); // TODO: Switch to UNAUTHORIZED
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_NOT_LOGGED), null));
                })
                .exception(UnauthorizedResponse.class, (e, ctx) -> {
                    ctx.status(HttpStatus.UNAUTHORIZED);
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_NOT_LOGGED), null));
                })
                .exception(NeedInitException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.SEE_OTHER);
                    ctx.header("Location", "/init");
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_NEED_INIT), Map.of("location", "/init")));
                })
                .exception(IllegalArgumentException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.BAD_REQUEST);
                    ctx.json(new StdResp(false, e.getMessage(), e.getMessage()));
                })
                .exception(RequirePBHPlusLicenseException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.PAYMENT_REQUIRED);
                    ctx.json(new StdResp(false, e.getMessage(), e.getMessage()));
                })
                .exception(BlockScannerException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.NOT_FOUND);
                    ctx.header("Server", "nginx");
                    ctx.result("""
                            <html>
                            <head><title>404 Not Found</title></head>
                            <body>
                            <center><h1>404 Not Found</h1></center>
                            <hr><center>nginx</center>
                            </body>
                            </html>
                            <!-- a padding to disable MSIE and Chrome friendly error page -->
                            <!-- a padding to disable MSIE and Chrome friendly error page -->
                            <!-- a padding to disable MSIE and Chrome friendly error page -->
                            <!-- a padding to disable MSIE and Chrome friendly error page -->
                            <!-- a padding to disable MSIE and Chrome friendly error page -->
                            <!-- a padding to disable MSIE and Chrome friendly error page -->""");
                    ctx.attribute("skipAfter", true);
                })
                .exception(DemoModeException.class, (e, ctx) -> {
                    ctx.status(HttpStatus.BAD_REQUEST);
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.DEMO_MODE_OPERATION_NOT_PERMITTED), null));
                })
                .exception(EndpointNotFound.class, (e, ctx) -> {
                    ctx.status(HttpStatus.METHOD_NOT_ALLOWED);
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_ROUTE_NOT_EXISTS, ctx.method(), ctx.path()), null));
                })
                .exception(Exception.class, (e, ctx) -> {
                    ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
                    ctx.json(new StdResp(false, tl(reqLocale(ctx), Lang.WEBAPI_INTERNAL_ERROR), null));
                    log.error("500 Internal Server Error", e);
                })
                .beforeMatched(ctx -> {
                    if (!securityCheck(ctx) && ExternalSwitch.parseBoolean("pbh.web.securityCheck.blockScanner", true)) {
                        throw new BlockScannerException();
                    }
                    if (ctx.routeRoles().isEmpty()) {
                        return;
                    }
                    if (ctx.routeRoles().contains(Role.ANYONE)) {
                        return;
                    }
                    if (ctx.routeRoles().contains(Role.PBH_PLUS)) {
                        if (licenseManager != null) {
                            if (!licenseManager.isFeatureEnabled("basic")) {
                                throw new RequirePBHPlusLicenseException("PBH Plus License not activated");
                            }
                        }
                    }
                    if (ctx.routeRoles().contains(Role.USER_WRITE)) {
                        if (ExternalSwitch.parseBoolean("pbh.demoMode")) {
                            throw new DemoModeException();
                        }
                    }
                    if (ctx.path().startsWith("/init")) {
                        return;
                    }
                    if (token == null || token.isBlank()) {
                        throw new NeedInitException();
                    }
                    String authenticated = ctx.sessionAttribute("authenticated");
                    if (authenticated != null && authenticated.equals(token)) {
                        return;
                    }
                    // 开始登陆验证
                    if (!allowAttemptLogin(WebUtil.userIp(ctx), ctx.userAgent())) {
                        throw new IPAddressBannedException();
                    }
                    TokenAuthResult tokenAuthResult = isContextAuthorized(ctx);
                    if (tokenAuthResult == TokenAuthResult.SUCCESS) {
                        var silentLoginSecret = ctx.queryParam("silentLogin");
                        markLoginSuccess(WebUtil.userIp(ctx), ctx.userAgent(), SharedObject.SILENT_LOGIN_TOKEN_FOR_GUI.equals(silentLoginSecret));
                        return;
                    }
                    if (tokenAuthResult == TokenAuthResult.FAILED) {
                        markLoginFailed(WebUtil.userIp(ctx), ctx.userAgent());
                    }
                    if (ExternalSwitch.parseBoolean("pbh.web.requireLogin", true)) {
                        throw new NotLoggedInException();
                    }
                })
                .options("/*", ctx -> ctx.status(200))
                .after(ctx -> {
                    if (ctx.attribute("skipAfter") != null) return;
                    ctx.header("Server", Main.getServerFingerprint());
                });
    }

    public void setSpaHandlerToReady() {
        this.spaHandler.set(this::handleSpaRequest);
        apiReady = true;
    }


    private void handleSpaRequest(@NotNull Context ctx) throws IOException {
        if (ctx.path().startsWith("/api")) {
            throw new EndpointNotFound(ctx.method(), ctx.path());
        }
        try (var in = this.getClass().getResourceAsStream("/static/index.html")) {
            if (in == null) {
                ctx.status(HttpStatus.NOT_FOUND);
                ctx.result("SPA index.html not found in classpath.");
                return;
            }
            String data = new String(in.readAllBytes());
            if (webuiAnalyticsEnabled) {
                data = data.replace("<title>PeerBanHelper</title>",
                        """
                                <title>PeerBanHelper</title>
                                <script>
                                        window.beforeSendHandler = function(type, payload) {
                                            payload.hostname = "privacy-redacted.local";
                                            payload.referrer = "http://privacy-redacted.local";
                                            try {
                                                if (payload.url.startsWith('http')) {
                                                    const urlObj = new URL(payload.url);
                                                    payload.url = "http://privacy-redacted.local" + urlObj.pathname + urlObj.search;
                                                } else {
                                                    payload.url = "http://privacy-redacted.local" + (payload.url.startsWith('/') ? payload.url : '/' + payload.url);
                                                }
                                            } catch (e) {
                                                payload.url = payload.url.replace(/^https?:\\/\\/[^/]+/, 'http://0.0.0.0');
                                            }
                                            return payload;
                                        };
                                </script>
                                <script defer src="https://uma.pbh-btn.com/script.js"
                                data-website-id="58076dc4-266e-4984-abb6-7c48afa22d4d"
                                data-exclude-search="true"
                                data-exclude-ip="true"
                                data-exclude-token="true"
                                data-before-send="beforeSendHandler"
                                ></script>
                                """);
            }
            ctx.html(data);
        }
    }

    private void reloadConfig() {
        this.webuiAnalyticsEnabled = Main.getMainConfig().getBoolean("privacy.analytics", true);
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    private boolean securityCheck(Context ctx) {
        var userAgent = ctx.userAgent();
        if (userAgent == null) return false;
        if (userAgent.isBlank()) return false;
        var ua = userAgent.toLowerCase();
        for (String s : blockUserAgent) {
            if (ua.contains(s)) {
                return false;
            }
        }
        return true;
    }

    @NotNull
    public TokenAuthResult isContextAuthorized(Context ctx) {
        var tk = "";
        String authToken = ctx.header("Authorization");
        if (authToken != null) {
            if (authToken.startsWith("Bearer ")) {
                tk = authToken.substring(7);
            }
        } else {
            tk = ctx.queryParam("token");
        }
        if (StringUtils.isEmpty(tk)) {
            return TokenAuthResult.NO_AUTH_TOKEN_PROVIDED;
        }
        return token.equals(tk) ? TokenAuthResult.SUCCESS : TokenAuthResult.FAILED;
    }

    public void start(String host, int port, String token) {
        this.token = token;
        javalin.start(host, port);
        this.started = true;
    }

    public RoutesConfig routes() {
        return this.javalin.unsafe.routes;
    }

    public DocumentedRoutes documentedRoutes() {
        return new DocumentedRoutes(routes());
    }

    private void handleOpenApi(Context context, boolean html) {
        if (!apiReady) {
            context.status(HttpStatus.SERVICE_UNAVAILABLE);
            return;
        }
        var document = OpenApiDocument.generate(javalin.unsafe.internalRouter.allHttpHandlers());
        if (html) {
            context.header("Cache-Control", "no-store");
            context.html(OpenApiHtml.render(document));
        } else {
            context.json(document);
        }
    }

    public String reqLocale(Context context) {
        return reqLocale(context.header("Accept-Language"));
    }

    public String reqLocale(String headerLocale) {
        for (AcceptLanguages requestLocale : requestLocales(headerLocale)) {
            String pbhCode = requestLocale.code.toLowerCase(Locale.ROOT).replace("-", "_");
            if (TextManager.INSTANCE_HOLDER.getAvailableLanguages().contains(pbhCode)) {
                return pbhCode;
            }
        }
        return Main.DEF_LOCALE;
    }

    private List<AcceptLanguages> requestLocales(Context context) {
        return requestLocales(context.header("Accept-Language"));
    }

    private List<AcceptLanguages> requestLocales(String headerLocale) {
        if (headerLocale == null) {
            return List.of(new AcceptLanguages(Main.DEF_LOCALE, 1.0f));
        }
        // zh-CN,zh;q=0.9,en;q=0.8,en-GB;q=0.7,en-US;q=0.6
        // zh
        List<AcceptLanguages> preferLocales = new ArrayList<>();
        String[] browserRequested = headerLocale.split(",");
        for (String s : browserRequested) {
            String[] localeSettings = s.split(";");
            String localeCode = localeSettings[0];
            float prefer = 1.0f;
            try {
                if (localeSettings.length > 1) {
                    prefer = Float.parseFloat(localeSettings[1].substring(2));
                }
            } catch (Exception e) {
                Sentry.captureException(e);
            }
            preferLocales.add(new AcceptLanguages(localeCode, prefer));
        }
        preferLocales.sort(Comparator.reverseOrder());
        return preferLocales;
    }

    @SneakyThrows(ExecutionException.class)
    public boolean allowAttemptLogin(String ip, String userAgent) {
        var counter = FAIL2BAN.get(getPrefixedIPAddr(ip), () -> new AtomicInteger(0));
        boolean allowed = counter.get() <= 10;
        if (!allowed) {
            log.warn(tlUI(Lang.WEBUI_SECURITY_LOGIN_FAILED_FAIL2BAN, ip, userAgent));
        }
        return allowed;
    }

    @SneakyThrows(ExecutionException.class)
    public synchronized void markLoginFailed(String ip, String userAgent) {
        var counter = FAIL2BAN.get(getPrefixedIPAddr(ip), () -> new AtomicInteger(0));
        counter.incrementAndGet();
        log.warn(tlUI(Lang.WEBUI_SECURITY_LOGIN_FAILED, ip, userAgent));
    }

    private IPAddress getPrefixedIPAddr(String ip) {
        var ipAddr = IPAddressUtil.getIPAddress(ip);
        if (ipAddr.isIPv4Convertible()) {
            ipAddr = ipAddr.toIPv4();
        }
        if (ipAddr.isIPv4()) {
            ipAddr = ipAddr.toPrefixBlock(24);
        } else {
            ipAddr = ipAddr.toPrefixBlock(50);
        }
        return ipAddr;
    }

    @SneakyThrows(ExecutionException.class)
    public synchronized void markLoginSuccess(String ip, String userAgent, boolean silent) {
        var ipBlock = getPrefixedIPAddr(ip);
        var counter = FAIL2BAN.get(ipBlock, () -> new AtomicInteger(0));
        counter.set(0);
        if (LOGIN_SESSION_TIMETABLE.getIfPresent(ipBlock) == null) {
            LOGIN_SESSION_TIMETABLE.put(ipBlock, System.currentTimeMillis());
            log.info(tlUI(Lang.WEBUI_SECURITY_LOGIN_SUCCESS, ip, userAgent));
            if (!silent) {
                Main.getGuiManager().createNotification(Level.INFO,
                        tlUI(Lang.WEBUI_SECURITY_LOGIN_SUCCESS_NOTIFICATION_TITLE),
                        tlUI(Lang.WEBUI_SECURITY_LOGIN_SUCCESS_NOTIFICATION_DESCRIPTION, ip, userAgent));
            }
        }
    }

    private Cache<@NotNull IPAddress, @NotNull AtomicInteger> fail2Ban() {
        return FAIL2BAN;
    }

    public record AcceptLanguages(String code, float prefer) implements Comparable<AcceptLanguages> {
        @Override
        public int compareTo(@NotNull JavalinWebContainer.AcceptLanguages o) {
            return Float.compare(prefer, o.prefer);
        }
    }

    public enum TokenAuthResult {
        NO_AUTH_TOKEN_PROVIDED,
        SUCCESS,
        FAILED
    }
}
