package com.ghostchu.peerbanhelper.web.openapi;

import io.javalin.http.sse.SseClient;

import java.io.Serializable;
import java.util.function.Consumer;

@FunctionalInterface
public interface DocumentedSseHandler extends Consumer<SseClient>, Serializable {}
