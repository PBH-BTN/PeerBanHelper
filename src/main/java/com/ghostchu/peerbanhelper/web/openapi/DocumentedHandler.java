package com.ghostchu.peerbanhelper.web.openapi;

import io.javalin.http.Handler;

import java.io.Serializable;

/**
 * Serializable SAM allows registration to identify the target of a direct Java method reference.
 */
@FunctionalInterface
public interface DocumentedHandler extends Handler, Serializable {}
