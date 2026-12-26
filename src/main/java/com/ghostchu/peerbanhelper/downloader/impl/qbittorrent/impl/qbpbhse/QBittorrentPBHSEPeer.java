package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.qbpbhse;

import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.QBittorrentPeer;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Getter;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

@Getter
public final class QBittorrentPBHSEPeer extends QBittorrentPeer {
    private transient JsonObject peerInfo;
    private transient JsonObject socialExtInfo;
    private transient byte[] rawPeerId;
    private transient String peerId;
    private transient String rawClientName;
    private transient List<String> extensions = Collections.emptyList();

    static QBittorrentPBHSEPeer parse(JsonObject json) {
        var peer = JsonUtil.getGson().fromJson(json, QBittorrentPBHSEPeer.class);
        if (json.get("ext_peer_info") instanceof JsonObject info) {
            // Avoid retaining the per-piece bitmap in every live peer snapshot.
            info.remove("pieces");
            peer.peerInfo = info;
        }
        if (json.get("ext_se_socialext_info") instanceof JsonObject info) {
            peer.socialExtInfo = info;
        }
        if (json.get("ext_peer_extensions") instanceof JsonArray arr) {
            List<String> list = new ArrayList<>(arr.size());
            for (JsonElement element : arr) {
                if (element != null && element.isJsonPrimitive()) {
                    list.add(element.getAsString());
                }
            }
            peer.extensions = list;
        }
        byte[] id = decode(json, "ext_raw_peer_id_client");
        if (id.length == 20) {
            peer.rawPeerId = id;
            // Keep the random binary suffix out of history, logs and BTN reports.
            String prefix = new String(id, 0, 8, StandardCharsets.ISO_8859_1);
            if (!prefix.isBlank() && prefix.chars().noneMatch(Character::isISOControl)) {
                peer.peerId = prefix;
            }
        }
        try {
            byte[] bytes = decode(json, "ext_raw_peer_name_client");
            String name = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (!name.isBlank() && name.chars().noneMatch(Character::isISOControl)) {
                peer.rawClientName = name;
            }
        } catch (CharacterCodingException ignored) {
            // Keep qBittorrent's display name for non-UTF-8 handshakes.
        }
        return peer;
    }

    private static byte[] decode(JsonObject json, String field) {
        if (json.has(field) && json.get(field).isJsonPrimitive()) {
            try {
                return Base64.getDecoder().decode(json.get(field).getAsString());
            } catch (IllegalArgumentException ignored) {
                // An invalid extension must not discard the peer.
            }
        }
        return new byte[0];
    }

    @Override
    public String getPeerId() {
        return peerId != null ? peerId : super.getPeerId();
    }

    @Override
    public String getClientName() {
        return rawClientName != null ? rawClientName : super.getClientName();
    }

    @Override
    public List<String> getExtensions() {
        return extensions != null ? extensions : Collections.emptyList();
    }
}
