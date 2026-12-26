package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.module.impl.webapi.dto.BanDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.BanLogDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.DownloaderStatusDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PopulatedPeerDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.ReplaceTrackerDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.WebUILogEntryDTO;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PilotSchemaTest {
    @Test
    void describesLogLevelsAndFieldsInPilotSchemas() {
        SchemaGenerator schemas = new SchemaGenerator();
        schemas.schema(TypeToken.getParameterized(PBHPage.class, BanLogDTO.class).getType());
        schemas.schema(TypeToken.getParameterized(PBHPage.class, BanDTO.class).getType());
        schemas.schema(PopulatedPeerDTO[].class);
        schemas.schema(DownloaderStatusDTO.class);
        schemas.schema(ReplaceTrackerDTO.class);
        JsonObject log = schemas.inline(WebUILogEntryDTO.class);
        JsonObject level = log.getAsJsonObject("properties").getAsJsonObject("level");
        assertEquals(List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR"),
                level.getAsJsonArray("enum").asList().stream().map(JsonElement::getAsString).toList());
        assertEquals(Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR"),
                level.getAsJsonObject("x-enumDescriptions").keySet());
        for (JsonElement description : level.getAsJsonObject("x-enumDescriptions").asMap().values()) {
            assertFalse(description.getAsString().isBlank());
        }

        for (var component : schemas.components().entrySet()) {
            assertDescribedFields(component.getKey(), component.getValue().getAsJsonObject());
        }
    }

    @Test
    void documentsEachDownloaderConfigurationAndTheDelugeAlias() {
        SchemaGenerator schemas = new SchemaGenerator();
        JsonObject body = DownloaderCreateBody.schema(schemas);
        assertTrue(body.getAsJsonArray("required").contains(new JsonPrimitive("id")));
        assertTrue(body.getAsJsonArray("required").contains(new JsonPrimitive("config")));

        List<JsonObject> variants = body.getAsJsonObject("properties").getAsJsonObject("config")
                .getAsJsonArray("oneOf").asList().stream().map(JsonElement::getAsJsonObject).toList();
        assertEquals(8, variants.size());
        for (JsonObject variant : variants) {
            assertTrue(variant.getAsJsonArray("required").contains(new JsonPrimitive("type")));
            assertDescribedFields(variant.get("title").getAsString(), variant);
        }

        Map<String, String> selectors = Map.of(
                "qBittorrent", "qBittorrent",
                "qBittorrentEE", "qBittorrent Enhanced Edition",
                "qbpbhse", "qBittorrent Shield Edition",
                "Transmission", "Transmission",
                "BiglyBT", "BiglyBT",
                "DELUGE", "Deluge",
                "RaccoonFink/Deluge", "Deluge",
                "BitComet", "BitComet",
                "Aria2Next", "Aria2Next");
        selectors.forEach((selector, title) -> assertEquals(List.of(title), variants.stream()
                .filter(variant -> typePattern(variant).matcher(selector).matches())
                .map(variant -> variant.get("title").getAsString()).toList(), selector));
        assertTrue(variants.stream().noneMatch(variant -> typePattern(variant).matcher("unknown").matches()));

        JsonObject basicAuth = schemas.components().getAsJsonObject("QBittorrentBasicAuth");
        assertEquals(Set.of("user", "pass"), basicAuth.getAsJsonObject("properties").keySet());
        assertDescribedFields("QBittorrentBasicAuth", basicAuth);
    }

    private static void assertDescribedFields(String name, JsonObject schema) {
        if (!schema.has("properties")) {
            return;
        }
        for (var property : schema.getAsJsonObject("properties").entrySet()) {
            JsonElement description = property.getValue().getAsJsonObject().get("description");
            assertTrue(description != null && !description.getAsString().isBlank(), name + "." + property.getKey());
        }
    }

    private static Pattern typePattern(JsonObject variant) {
        return Pattern.compile(variant.getAsJsonObject("properties").getAsJsonObject("type").get("pattern").getAsString());
    }
}
