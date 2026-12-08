package com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.impl.enhanced;

import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.QBittorrentBasicAuth;
import com.ghostchu.peerbanhelper.downloader.impl.qbittorrent.QBittorrentConfig;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;

import java.util.Objects;

@NoArgsConstructor
@Data
public final class QBittorrentEEConfigImpl implements QBittorrentConfig {
    @ApiField(value = "Downloader type. Use qbittorrentee in any letter case", required = true)
    private String type;
    @ApiField(value = "Display name used to identify the downloader in PeerBanHelper", nullable = true)
    private String name;
    @ApiField(value = "Base URL of the qBittorrent Enhanced Edition Web UI, before /api/v2", nullable = true)
    private String endpoint;
    @ApiField(value = "Username for the downloader Web UI or RPC service", nullable = true)
    private String username;
    @ApiField(value = "Password for the downloader Web UI or RPC service", nullable = true)
    private String password;
    @ApiField(value = "API key used in place of the Web UI username and password", nullable = true)
    private String apiKey;
    @ApiField(value = "HTTP Basic credentials for a reverse proxy. Supply an empty object when unused", required = true)
    private QBittorrentBasicAuth basicAuth;
    @ApiField("Apply individual new bans when an incremental update is possible")
    private boolean incrementBan;
    @ApiField("Verify TLS certificates for HTTPS connections")
    private boolean verifySsl;
    @ApiField("Use the Enhanced Edition shadow-ban API for peer bans")
    private boolean useShadowBan;
    @ApiField("Exclude private torrents from monitoring")
    private boolean ignorePrivate;
    @ApiField("Pause PeerBanHelper monitoring for this downloader")
    private boolean paused;

    public static QBittorrentEEConfigImpl readFromYaml(ConfigurationSection section, String alternativeName) {
        QBittorrentEEConfigImpl config = new QBittorrentEEConfigImpl();
        config.setType("qbittorrentee");
        config.setName(section.getString("name", alternativeName));
        config.setEndpoint(section.getString("endpoint"));
        if (config.getEndpoint().endsWith("/")) { // 浏览器复制党 workaround 一下， 避免连不上的情况
            config.setEndpoint(config.getEndpoint().substring(0, config.getEndpoint().length() - 1));
        }
        config.setUsername(section.getString("username", ""));
        config.setPassword(section.getString("password", ""));
        config.setApiKey(section.getString("api-key", ""));
        QBittorrentBasicAuth basicauthDTO = new QBittorrentBasicAuth();
        basicauthDTO.setUser(section.getString("basic-auth.user"));
        basicauthDTO.setPass(section.getString("basic-auth.pass"));
        config.setBasicAuth(basicauthDTO);
        config.setIncrementBan(section.getBoolean("increment-ban", false));
        config.setUseShadowBan(section.getBoolean("use-shadow-ban", false));
        config.setVerifySsl(section.getBoolean("verify-ssl", true));
        config.setIgnorePrivate(section.getBoolean("ignore-private", false));
        config.setPaused(section.getBoolean("paused", false));
        return config;
    }

    @Override
    public YamlConfiguration saveToYaml() {
        YamlConfiguration section = new YamlConfiguration();
        section.set("type", "qbittorrentee");
        section.set("name", name);
        section.set("endpoint", endpoint);
        section.set("username", username);
        section.set("password", password);
        section.set("api-key", Objects.requireNonNullElse(apiKey, ""));
        section.set("basic-auth.user", Objects.requireNonNullElse(basicAuth.getUser(), ""));
        section.set("basic-auth.pass", Objects.requireNonNullElse(basicAuth.getPass(), ""));
        section.set("increment-ban", incrementBan);
        section.set("use-shadow-ban", useShadowBan);
        section.set("verify-ssl", verifySsl);
        section.set("ignore-private", ignorePrivate);
        section.set("paused", paused);
        return section;
    }
}
