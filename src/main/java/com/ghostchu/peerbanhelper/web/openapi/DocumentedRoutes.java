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

public record DocumentedRoutes(RoutesConfig routes) {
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
