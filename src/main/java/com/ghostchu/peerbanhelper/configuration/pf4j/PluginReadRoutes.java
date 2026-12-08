package com.ghostchu.peerbanhelper.configuration.pf4j;

import io.javalin.http.Context;
import org.pf4j.ExtensionPoint;

import java.util.Map;
import java.util.function.Consumer;

/** GET handlers under /api/plugins/{pluginId}/routes/{name}, protected by USER_READ. */
public interface PluginReadRoutes extends ExtensionPoint {
    Map<String, Consumer<Context>> readRoutes();
}
