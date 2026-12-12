package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.downloader.impl.aria2next.Aria2Next;
import com.ghostchu.peerbanhelper.downloader.impl.biglybt.BiglyBT;
import com.ghostchu.peerbanhelper.downloader.impl.bitcomet.BitComet;
import com.ghostchu.peerbanhelper.downloader.impl.deluge.Deluge;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.QBittorrentConfigImpl;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.enhanced.QBittorrentEEConfigImpl;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.qbpbhse.QBittorrentPBHSEConfigImpl;
import com.ghostchu.peerbanhelper.downloader.impl.transmission.Transmission;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class DownloaderCreateBody {
    private static final Pattern TYPE_LETTER = Pattern.compile("[a-z]");

    private DownloaderCreateBody() {
    }

    public static JsonObject schema(SchemaGenerator schemas) {
        JsonArray variants = new JsonArray();
        variants.add(config(schemas, QBittorrentConfigImpl.class, "qBittorrent", "qbittorrent"));
        variants.add(config(schemas, QBittorrentEEConfigImpl.class, "qBittorrent Enhanced Edition", "qbittorrentee"));
        variants.add(config(schemas, QBittorrentPBHSEConfigImpl.class, "qBittorrent Shield Edition", "qbpbhse"));
        variants.add(config(schemas, Transmission.Config.class, "Transmission", "transmission"));
        variants.add(config(schemas, BiglyBT.Config.class, "BiglyBT", "biglybt"));
        variants.add(config(schemas, Deluge.Config.class, "Deluge", "deluge", "raccoonfink/deluge"));
        variants.add(config(schemas, BitComet.Config.class, "BitComet", "bitcomet"));
        variants.add(config(schemas, Aria2Next.Config.class, "Aria2Next", "aria2next"));

        JsonObject config = new JsonObject();
        config.addProperty("description", "Downloader settings selected by the case-insensitive type field");
        config.add("oneOf", variants);

        JsonObject id = SchemaGenerator.type("string");
        id.addProperty("description", "Client-supplied identifier that uniquely identifies the downloader");

        JsonObject properties = new JsonObject();
        properties.add("id", id);
        properties.add("config", config);

        return SchemaGenerator.object(properties, "id", "config");
    }

    private static JsonObject config(SchemaGenerator schemas, Class<?> configType, String title, String... selectors) {
        JsonObject variant = schemas.inline(configType);
        variant.addProperty("title", title);
        // Letter classes work with ECMAScript patterns, which have no portable inline case flag.
        String pattern = Stream.of(selectors)
                .map(selector -> TYPE_LETTER.matcher(selector).replaceAll(match ->
                        "[" + match.group() + Character.toUpperCase(match.group().charAt(0)) + "]"))
                .collect(Collectors.joining("|", "^(?:", ")$(?![\\s\\S])"));
        // Java's Locale.ROOT also lowercases the Kelvin sign to k.
        pattern = pattern.replace("[kK]", "[kK\\u212A]");
        variant.getAsJsonObject("properties").getAsJsonObject("type").addProperty("pattern", pattern);
        return variant;
    }
}
