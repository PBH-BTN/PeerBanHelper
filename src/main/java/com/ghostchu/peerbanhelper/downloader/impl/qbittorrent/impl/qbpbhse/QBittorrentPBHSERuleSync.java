package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.qbpbhse;

import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import lombok.extern.slf4j.Slf4j;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
final class QBittorrentPBHSERuleSync {
    private final OkHttpClient client;
    private final String endpoint;
    private final JsonPrimitive marker;
    private final QBittorrentPBHSEConfigImpl config;
    private Rules applied;
    private long retryAfter;

    QBittorrentPBHSERuleSync(OkHttpClient client, String endpoint, String id, QBittorrentPBHSEConfigImpl config) {
        this.client = client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build();
        this.endpoint = endpoint;
        this.marker = new JsonPrimitive("PeerBanHelper:" + id);
        this.config = config;
    }

    synchronized void invalidate() {
        applied = null;
    }

    synchronized void sync(ConfigurationSection profile) {
        if (System.currentTimeMillis() < retryAfter) return;
        try {
            Rules rules = new Rules(read(profile, "peer-id"), read(profile, "client-name"));
            if (rules.equals(applied)) return;

            JsonObject preferences = JsonUtil.readObject(execute(new Request.Builder().url(endpoint + "/app/preferences").build()));
            JsonObject changes = new JsonObject();
            // Never change the remote private-torrent policy, which also affects non-PBH filters.
            boolean privateConflict = config.isSyncRules() && config.isIgnorePrivate()
                    && !new JsonPrimitive(true).equals(preferences.get("shield_ignore_private_torrents"));
            if (privateConflict) {
                log.warn("Cannot sync {} rules while Shield Edition filtering includes private torrents", marker);
            }
            merge(preferences, changes, "shield_peer_id_rules", privateConflict ? List.of() : rules.peerId());
            merge(preferences, changes, "shield_client_name_rules", privateConflict ? List.of() : rules.clientName());
            if (!changes.isEmpty()) {
                var body = new FormBody.Builder().add("json", changes.toString()).build();
                execute(new Request.Builder().url(endpoint + "/app/setPreferences").post(body).build());
            }
            applied = rules;
        } catch (IOException | RuntimeException e) {
            applied = null;
            retryAfter = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1);
            log.warn("Shield Edition rule sync failed for {}. Will retry in one minute.", marker, e);
        }
    }

    private String execute(Request request) throws IOException {
        try (var response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            return response.body().string();
        }
    }

    private List<String> read(ConfigurationSection profile, String name) {
        String path = "module." + name + "-blacklist.";
        return config.isSyncRules() && profile.getBoolean(path + "enabled") ? profile.getStringList(path + "banned-" + name) : List.of();
    }

    private void merge(JsonObject preferences, JsonObject changes, String key, List<String> rules) {
        if (!preferences.has(key) || !preferences.get(key).isJsonArray()) {
            throw new IllegalStateException("Missing Shield Edition preference " + key);
        }
        JsonArray current = preferences.getAsJsonArray(key);
        JsonArray merged = new JsonArray();
        for (var entry : current) {
            if (!marker.equals(entry.getAsJsonObject().get("comment"))) merged.add(entry);
        }
        for (String pattern : patterns(rules, key.equals("shield_peer_id_rules"))) {
            JsonObject rule = new JsonObject();
            rule.addProperty("matchType", "regex");
            rule.addProperty("pattern", pattern);
            rule.addProperty("enabled", true);
            rule.add("comment", marker);
            merged.add(rule);
        }
        if (!current.equals(merged)) changes.add(key, merged);
    }

    static List<String> patterns(List<String> rules, boolean peerId) {
        // Shield sees 20 Latin-1 bytes. PBH matches only the first eight, never the random suffix.
        String start = peerId ? "\\A(?=[^\\p{Cc}]{8})" : "\\A";
        String end = peerId ? "(?s:.{12})\\z" : "\\z";
        String rest = peerId ? "(?s:.{12,})\\z" : "";
        List<String> patterns = new ArrayList<>();
        for (String raw : rules) {
            var element = JsonParser.parseString(raw);
            if (!element.isJsonObject()) return List.of();
            var rule = element.getAsJsonObject();
            // A single FALSE result overrides every positive match in this PBH rule group.
            if (rule.has("if") || rule.has("hit") || rule.has("miss")) return List.of();
            if (!rule.has("content")) continue;
            String content = rule.get("content").getAsString();
            if (content.isEmpty()) continue;
            // Shield's literal matchers are case sensitive and its regex matcher searches substrings.
            String literal = "(?i)" + Pattern.quote(content);
            String pattern = switch (rule.get("method").getAsString()) {
                case "STARTS_WITH" -> start + literal + rest;
                case "ENDS_WITH" -> (peerId ? start + ".{0,8}" : "") + literal + end;
                case "CONTAINS" -> (peerId ? start + ".{0,8}" : "") + literal + rest;
                case "EQUALS" -> start + literal + end;
                // Only forward the common, single-line subset of Java and Qt regular expressions.
                case "REGEX" -> content.matches("[a-zA-Z0-9 _/:.*+?^$|-]+") && !(peerId && content.contains("$"))
                        ? start + "(?:" + content + ")" + end : null;
                default -> null;
            };
            if (pattern != null) patterns.add(pattern);
        }
        return patterns;
    }

    private record Rules(List<String> peerId, List<String> clientName) {
    }
}
