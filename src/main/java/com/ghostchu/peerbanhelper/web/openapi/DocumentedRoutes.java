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
    public void get(String path, Handler handler, Role role, ApiDoc doc) {
        add(HandlerType.GET, path, handler, role, doc);
    }

    public void post(String path, Handler handler, Role role, ApiDoc doc) {
        add(HandlerType.POST, path, handler, role, doc);
    }

    public void patch(String path, Handler handler, Role role, ApiDoc doc) {
        add(HandlerType.PATCH, path, handler, role, doc);
    }

    public void put(String path, Handler handler, Role role, ApiDoc doc) {
        add(HandlerType.PUT, path, handler, role, doc);
    }

    public void sse(String path, Consumer<SseClient> handler, Role role, ApiDoc doc) {
        get(path, new SseHandler(handler), role, doc);
    }

    private void add(HandlerType method, String path, Handler handler, Role role, ApiDoc doc) {
        routes.addEndpoint(new Endpoint(method, path, handler, Set.of(new Roles(Set.<RouteRole>of(role)), doc)));
    }
}
