package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.web.Role;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
import io.javalin.http.sse.SseClient;
import io.javalin.http.sse.SseHandler;
import io.javalin.router.Endpoint;
import io.javalin.security.Roles;
import io.javalin.security.RouteRole;

import java.util.Set;
import java.util.function.Consumer;

/**
 * Registers routes and their contracts together. Java method references can read {@link
 * ApiOperation} from the target handler: {@code routes.get(path, this::listItems,
 * Role.USER_READ)}. Metadata is resolved at registration, never while serving a request. Paths and
 * roles remain here. Use the explicit {@link ApiDoc} overload for lambda bodies, Kotlin SAM
 * adapters, or route-specific documentation for a shared handler. Explicit metadata takes
 * precedence over method annotations.
 */
public record DocumentedRoutes(RoutesConfig routes) {
    public DocumentedRoutes get(String path, DocumentedHandler handler, Role... roles) {
        return add(HandlerType.GET, path, handler, ApiAnnotations.resolve(handler), roles);
    }

    public DocumentedRoutes post(String path, DocumentedHandler handler, Role... roles) {
        return add(HandlerType.POST, path, handler, ApiAnnotations.resolve(handler), roles);
    }

    public DocumentedRoutes put(String path, DocumentedHandler handler, Role... roles) {
        return add(HandlerType.PUT, path, handler, ApiAnnotations.resolve(handler), roles);
    }

    public DocumentedRoutes patch(String path, DocumentedHandler handler, Role... roles) {
        return add(HandlerType.PATCH, path, handler, ApiAnnotations.resolve(handler), roles);
    }

    public DocumentedRoutes delete(String path, DocumentedHandler handler, Role... roles) {
        return add(HandlerType.DELETE, path, handler, ApiAnnotations.resolve(handler), roles);
    }

    public DocumentedRoutes sse(String path, DocumentedSseHandler handler, Role... roles) {
        return add(
                HandlerType.GET,
                path,
                new SseHandler(handler),
                ApiAnnotations.resolve(handler),
                roles);
    }

    public DocumentedRoutes get(String path, Handler handler, Role role, ApiDoc doc) {
        return add(HandlerType.GET, path, handler, doc, role);
    }

    public DocumentedRoutes post(String path, Handler handler, Role role, ApiDoc doc) {
        return add(HandlerType.POST, path, handler, doc, role);
    }

    public DocumentedRoutes patch(String path, Handler handler, Role role, ApiDoc doc) {
        return add(HandlerType.PATCH, path, handler, doc, role);
    }

    public DocumentedRoutes put(String path, Handler handler, Role role, ApiDoc doc) {
        return add(HandlerType.PUT, path, handler, doc, role);
    }

    public DocumentedRoutes sse(String path, Consumer<SseClient> handler, Role role, ApiDoc doc) {
        return get(path, new SseHandler(handler), role, doc);
    }

    public DocumentedRoutes delete(String path, Handler handler, Role role, ApiDoc doc) {
        return add(HandlerType.DELETE, path, handler, doc, role);
    }

    public DocumentedRoutes get(String path, Handler handler, ApiDoc doc, Role... roles) {
        return add(HandlerType.GET, path, handler, doc, roles);
    }

    private DocumentedRoutes add(
            HandlerType method, String path, Handler handler, ApiDoc doc, Role... roles) {
        routes.addEndpoint(
                new Endpoint(
                        method, path, handler, Set.of(new Roles(Set.<RouteRole>of(roles)), doc)));
        return this;
    }
}
