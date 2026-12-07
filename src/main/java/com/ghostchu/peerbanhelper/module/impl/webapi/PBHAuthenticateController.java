package com.ghostchu.peerbanhelper.module.impl.webapi;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.body.LoginRequestBody;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.util.SharedObject;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.exception.IPAddressBannedException;
import com.ghostchu.peerbanhelper.web.exception.NeedInitException;
import com.ghostchu.peerbanhelper.web.openapi.ApiError;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiParameter;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonObject;

import io.javalin.http.Context;
import io.javalin.http.HttpStatus;

import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public final class PBHAuthenticateController extends AbstractFeatureModule {
    @Autowired
    private JavalinWebContainer webContainer;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Authenticate";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-authenticate";
    }

    @Override
    public void onEnable() {
        webContainer
                .documentedRoutes()
                .post("/api/auth/login", this::handleLogin, Role.ANYONE)
                .post("/api/auth/logout", this::handleLogout, Role.ANYONE);
    }

    @ApiOperation(summary = "Clear session authentication", tag = "Authentication")
    private void handleLogout(Context ctx) {
        ctx.sessionAttribute("authenticated", null);
        ctx.json(new StdResp(true, "success", null));
    }

    @ApiOperation(
            summary = "Authenticate and establish a browser session",
            tag = "Authentication",
            requestSchema = HandleLoginRequestSchema.class,
            description =
                    "Establishes an authenticated JSESSIONID cookie. No previous login is"
                        + " required.",
            parameters = {
                @ApiParameter(
                        name = "silentLogin",
                        required = false,
                        description = "Internal desktop login marker; does not replace the token.",
                        type = String.class)
            },
            errors = {
                @ApiError(status = 400, description = "Missing login body.", payload = Void.class),
                @ApiError(
                        status = 401,
                        description = "Invalid or empty token.",
                        payload = Void.class),
                @ApiError(
                        status = 303,
                        description = "Initialization required; Location points to /init.",
                        payload = Object.class),
                @ApiError(
                        status = 429,
                        description = "Too many login attempts.",
                        payload = Void.class)
            })
    private void handleLogin(Context ctx) throws NeedInitException, IPAddressBannedException {
//        if (webContainer.getToken() == null || webContainer.getToken().isBlank()) {
//            ctx.status(HttpStatus.OK);
//            ctx.json(Map.of("message", "Don't cry okay? Here is dummy success response, let's show OOBE page, it's fine?"));
//            return;
//        }
        if (webContainer.getToken() == null || webContainer.getToken().isBlank()) {
            throw new NeedInitException();
        }
        if (!webContainer.allowAttemptLogin(userIp(ctx), ctx.userAgent())) {
            throw new IPAddressBannedException();
        }
        if (!ExternalSwitch.parseBoolean("pbh.web.requireLogin", true)) {
            webContainer.markLoginSuccess(userIp(ctx), ctx.userAgent(), false);
            ctx.sessionAttribute("authenticated", webContainer.getToken());
            ctx.json(new StdResp(true, "DEBUG: Skipping WebUI login", null));
            return;
        }
        LoginRequestBody loginRequestBody = ctx.bodyAsClass(LoginRequestBody.class);
        if (loginRequestBody == null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.WEBAPI_AUTH_INVALID_TOKEN), null));
            return;
        }
        if ("".equalsIgnoreCase(loginRequestBody.getToken())) {
            ctx.status(HttpStatus.UNAUTHORIZED);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.WEBAPI_AUTH_INVALID_TOKEN), null));
            return;
        }
        if (!webContainer.getToken().equals(loginRequestBody.getToken())) {
            ctx.status(HttpStatus.UNAUTHORIZED);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.WEBAPI_AUTH_INVALID_TOKEN), null));
            webContainer.markLoginFailed(userIp(ctx), ctx.userAgent());
            return;
        }
        var silentLoginSecret = ctx.queryParam("silentLogin");
        webContainer.markLoginSuccess(userIp(ctx), ctx.userAgent(), SharedObject.SILENT_LOGIN_TOKEN_FOR_GUI.equals(silentLoginSecret));
        ctx.sessionAttribute("authenticated", webContainer.getToken());
        ctx.json(new StdResp(true, tl(locale(ctx), Lang.WEBAPI_AUTH_OK), null));
    }


    @Override
    public void onDisable() {

    }


    private static final class HandleLoginRequestSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.required(
                    "token",
                    ApiSchemas.described(ApiSchemas.type("string"), "Configured server token."));
        }
    }
}
