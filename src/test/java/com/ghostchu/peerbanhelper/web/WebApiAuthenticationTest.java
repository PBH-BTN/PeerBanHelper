package com.ghostchu.peerbanhelper.web;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.PBHAuthenticateController;
import com.ghostchu.peerbanhelper.module.impl.webapi.body.LoginRequestBody;
import com.ghostchu.peerbanhelper.pbhplus.LicenseManager;
import com.ghostchu.peerbanhelper.text.TextManager;
import com.ghostchu.peerbanhelper.util.SharedObject;
import com.ghostchu.peerbanhelper.web.exception.*;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.simplereloadlib.ReloadManager;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
import io.javalin.http.HttpStatus;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebApiAuthenticationTest {
    private static final String TOKEN = "test-api-token";
    private static final String IP = "192.0.2.1";
    private static final String USER_AGENT = "WebApiAuthenticationTest";
    private MockedStatic<Main> main;
    private MockedStatic<ExternalSwitch> switches;
    private MockedStatic<TextManager> translations;
    private JavalinWebContainer container;
    private Context ctx;
    private Handler authentication;

    @BeforeEach
    void setUp() throws Exception {
        main = mockStatic(Main.class);
        main.when(Main::getMainConfig).thenReturn(new YamlConfiguration());
        main.when(Main::getReloadManager).thenReturn(mock(ReloadManager.class));
        switches = mockStatic(ExternalSwitch.class);
        switches.when(() -> ExternalSwitch.parseBoolean(anyString(), anyBoolean()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        switches.when(() -> ExternalSwitch.parseInt(anyString(), anyInt()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        translations = mockStatic(TextManager.class);
        container = spy(new JavalinWebContainer());
        container.setToken(TOKEN);
        doReturn("en_us").when(container).reqLocale(any(Context.class));
        container.setupJavalin();
        authentication = container.getJavalin().unsafe.internalRouter.allHttpHandlers().stream()
                .map(parsed -> parsed.endpoint)
                .filter(endpoint -> endpoint.method == HandlerType.BEFORE_MATCHED)
                .findFirst().orElseThrow().handler;

        var controller = new PBHAuthenticateController();
        inject(controller, PBHAuthenticateController.class, "webContainer", container);
        inject(controller, AbstractFeatureModule.class, "javalinWebContainer", container);
        controller.onEnable();
        ctx = mock(Context.class);
        when(ctx.ip()).thenReturn(IP);
        when(ctx.userAgent()).thenReturn(USER_AGENT);
        when(ctx.path()).thenReturn("/api/test");
        when(ctx.routeRoles()).thenReturn(Set.of(Role.USER_READ));
    }

    @AfterEach
    void tearDown() {
        if (container != null && container.getJavalin() != null) container.getJavalin().stop();
        if (translations != null) translations.close();
        if (switches != null) switches.close();
        if (main != null) main.close();
    }

    @ParameterizedTest
    @CsvSource(value = {
            "<null>, <null>, NO_AUTH_TOKEN_PROVIDED",
            "<null>, '', NO_AUTH_TOKEN_PROVIDED",
            "<null>, test-api-token, SUCCESS",
            "<null>, wrong, FAILED",
            "Bearer test-api-token, <null>, SUCCESS",
            "Bearer wrong, test-api-token, FAILED",
            "Bearer test-api-token, wrong, SUCCESS",
            "Basic test-api-token, test-api-token, NO_AUTH_TOKEN_PROVIDED",
            "bearer test-api-token, test-api-token, NO_AUTH_TOKEN_PROVIDED",
            "'', test-api-token, NO_AUTH_TOKEN_PROVIDED"
    }, nullValues = "<null>")
    void tokenSourcesAndHeaderPrecedence(String header, String query,
                                        JavalinWebContainer.TokenAuthResult expected) {
        when(ctx.header("Authorization")).thenReturn(header);
        when(ctx.queryParam("token")).thenReturn(query);
        assertEquals(expected, container.isContextAuthorized(ctx));
    }

    @Test
    void emptyBearerDoesNotFallBackToQueryToken() {
        when(ctx.header("Authorization")).thenReturn("Bearer ");
        when(ctx.queryParam("token")).thenReturn(TOKEN);
        assertEquals(JavalinWebContainer.TokenAuthResult.NO_AUTH_TOKEN_PROVIDED,
                container.isContextAuthorized(ctx));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void protectedRoutesAndLoginRequireInitialization(String token) {
        container.setToken(token);
        assertThrows(NeedInitException.class, () -> authentication.handle(ctx));
        assertThrows(NeedInitException.class, () -> login().handle(ctx));
        verify(container, never()).allowAttemptLogin(anyString(), any());
        verify(ctx, never()).sessionAttribute(eq("authenticated"), any());
    }

    @Test
    void publicAndUnrestrictedRoutesDoNotRequireInitialization() throws Exception {
        container.setToken(null);
        when(ctx.routeRoles()).thenReturn(Set.of(Role.ANYONE));
        authentication.handle(ctx);
        when(ctx.routeRoles()).thenReturn(Set.of());
        authentication.handle(ctx);
        verify(container, never()).allowAttemptLogin(anyString(), any());
    }

    @Test
    void currentSessionBypassesTokenAndLoginAttempts() throws Exception {
        when(ctx.sessionAttribute("authenticated")).thenReturn(TOKEN);
        when(ctx.header("Authorization")).thenReturn("Bearer wrong");
        doReturn(false).when(container).allowAttemptLogin(IP, USER_AGENT);
        authentication.handle(ctx);
        verify(container, never()).allowAttemptLogin(anyString(), any());
    }

    @Test
    void rotatedTokenInvalidatesExistingSession() {
        when(ctx.sessionAttribute("authenticated")).thenReturn("old-token");
        assertThrows(NotLoggedInException.class, () -> authentication.handle(ctx));
        verify(container, never()).markLoginFailed(anyString(), any());
    }

    @Test
    void missingCredentialsAreRejectedWithoutCountingAFailure() {
        assertThrows(NotLoggedInException.class, () -> authentication.handle(ctx));
        verify(container, never()).markLoginFailed(anyString(), any());
    }

    @Test
    void incorrectCredentialsCountAsFailedLogin() {
        when(ctx.header("Authorization")).thenReturn("Bearer wrong");
        assertThrows(NotLoggedInException.class, () -> authentication.handle(ctx));
        verify(container).markLoginFailed(IP, USER_AGENT);
    }

    @Test
    void correctBearerAuthenticatesWithoutCreatingSession() throws Exception {
        when(ctx.header("Authorization")).thenReturn("Bearer " + TOKEN);
        doNothing().when(container).markLoginSuccess(IP, USER_AGENT, false);
        authentication.handle(ctx);
        verify(container).markLoginSuccess(IP, USER_AGENT, false);
        verify(ctx, never()).sessionAttribute(eq("authenticated"), any());
    }

    @Test
    void bannedAddressCannotUseCorrectTokenOrLogin() {
        doReturn(false).when(container).allowAttemptLogin(IP, USER_AGENT);
        when(ctx.header("Authorization")).thenReturn("Bearer " + TOKEN);
        assertThrows(IPAddressBannedException.class, () -> authentication.handle(ctx));
        assertThrows(IPAddressBannedException.class, () -> login().handle(ctx));
        verify(ctx, never()).bodyAsClass(LoginRequestBody.class);
        verify(container, never()).markLoginSuccess(anyString(), any(), anyBoolean());
    }

    @Test
    void demoModePreventsWritesEvenWithAuthenticatedSession() throws Exception {
        switches.when(() -> ExternalSwitch.parseBoolean(ExternalSwitch.DEMO_MODE.getKey())).thenReturn(true);
        when(ctx.sessionAttribute("authenticated")).thenReturn(TOKEN);
        when(ctx.routeRoles()).thenReturn(Set.of(Role.USER_WRITE));
        assertThrows(DemoModeException.class, () -> authentication.handle(ctx));
        when(ctx.routeRoles()).thenReturn(Set.of(Role.USER_READ));
        authentication.handle(ctx);
    }

    @Test
    void plusRoutesRequireLicenseAndAuthentication() throws Exception {
        var license = mock(LicenseManager.class);
        container.setLicenseManager(license);
        when(ctx.routeRoles()).thenReturn(Set.of(Role.USER_READ, Role.PBH_PLUS));
        when(ctx.sessionAttribute("authenticated")).thenReturn(TOKEN);
        assertThrows(RequirePBHPlusLicenseException.class, () -> authentication.handle(ctx));
        when(license.isFeatureEnabled("basic")).thenReturn(true);
        authentication.handle(ctx);
        when(ctx.sessionAttribute("authenticated")).thenReturn(null);
        assertThrows(NotLoggedInException.class, () -> authentication.handle(ctx));
    }

    @Test
    void missingLoginBodyReturnsBadRequest() throws Exception {
        login().handle(ctx);
        verify(ctx).status(HttpStatus.BAD_REQUEST);
        verify(ctx).json(argThat(value -> value instanceof StdResp response && !response.success()));
        verify(ctx, never()).sessionAttribute(eq("authenticated"), any());
        verify(container, never()).markLoginFailed(anyString(), any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"wrong", "TEST-API-TOKEN", " test-api-token "})
    void invalidLoginTokenDoesNotEstablishSession(String token) throws Exception {
        when(ctx.bodyAsClass(LoginRequestBody.class)).thenReturn(new LoginRequestBody(token));
        login().handle(ctx);
        verify(ctx).status(HttpStatus.UNAUTHORIZED);
        verify(ctx).json(argThat(value -> value instanceof StdResp response && !response.success()));
        verify(ctx, never()).sessionAttribute(eq("authenticated"), any());
        verify(container, never()).markLoginSuccess(anyString(), any(), anyBoolean());
        // The existing controller rejects an empty token before counting a failed attempt.
        verify(container, times("".equals(token) ? 0 : 1)).markLoginFailed(IP, USER_AGENT);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulLoginEstablishesSessionAndHonorsSilentMarker(boolean silent) throws Exception {
        when(ctx.bodyAsClass(LoginRequestBody.class)).thenReturn(new LoginRequestBody(TOKEN));
        when(ctx.queryParam("silentLogin")).thenReturn(silent ? SharedObject.SILENT_LOGIN_TOKEN_FOR_GUI : "wrong");
        doNothing().when(container).markLoginSuccess(IP, USER_AGENT, silent);
        login().handle(ctx);
        verify(container).markLoginSuccess(IP, USER_AGENT, silent);
        verify(ctx).sessionAttribute("authenticated", TOKEN);
        verify(ctx).json(argThat(value -> value instanceof StdResp response && response.success()));
        verify(container, never()).markLoginFailed(anyString(), any());
    }

    @Test
    void silentMarkerDoesNotReplaceToken() throws Exception {
        when(ctx.queryParam("silentLogin")).thenReturn(SharedObject.SILENT_LOGIN_TOKEN_FOR_GUI);
        when(ctx.bodyAsClass(LoginRequestBody.class)).thenReturn(new LoginRequestBody("wrong"));
        login().handle(ctx);
        verify(ctx).status(HttpStatus.UNAUTHORIZED);
        verify(ctx, never()).sessionAttribute(eq("authenticated"), any());
    }

    @Test
    void disabledLoginRequirementAllowsRequestsAndLoginWithoutBody() throws Exception {
        switches.when(() -> ExternalSwitch.parseBoolean(ExternalSwitch.WEB_REQUIRE_LOGIN.getKey(), true)).thenReturn(false);
        authentication.handle(ctx);
        doNothing().when(container).markLoginSuccess(IP, USER_AGENT, false);
        login().handle(ctx);
        verify(ctx).sessionAttribute("authenticated", TOKEN);
        verify(ctx, never()).bodyAsClass(LoginRequestBody.class);
    }

    @Test
    void logoutClearsSession() throws Exception {
        route("/api/auth/logout").handle(ctx);
        verify(ctx).sessionAttribute("authenticated", null);
        verify(ctx).json(new StdResp(true, "success", null));
    }

    @ParameterizedTest
    @CsvSource({
            "192.0.2.1, 192.0.2.254, 192.0.3.1",
            "2001:db8::1, 2001:db8:0:3fff::1, 2001:db8:0:4000::1"
    })
    void failureLimitIsSharedWithinPrefixAndSuccessResetsIt(String address, String samePrefix,
                                                           String otherPrefix) {
        for (int failures = 0; failures < 10; failures++) container.markLoginFailed(address, USER_AGENT);
        assertTrue(container.allowAttemptLogin(address, USER_AGENT));
        container.markLoginFailed(address, USER_AGENT);
        assertFalse(container.allowAttemptLogin(address, USER_AGENT));
        assertFalse(container.allowAttemptLogin(samePrefix, USER_AGENT));
        assertTrue(container.allowAttemptLogin(otherPrefix, USER_AGENT));
        container.markLoginSuccess(samePrefix, USER_AGENT, true);
        assertTrue(container.allowAttemptLogin(address, USER_AGENT));
    }

    private Handler login() {
        return route("/api/auth/login");
    }

    private Handler route(String path) {
        return container.getJavalin().unsafe.internalRouter.allHttpHandlers().stream()
                .map(parsed -> parsed.endpoint)
                .filter(endpoint -> endpoint.method == HandlerType.POST && endpoint.path.equals(path))
                .findFirst().orElseThrow().handler;
    }

    private static void inject(Object target, Class<?> owner, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
