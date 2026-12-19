package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.BanList;
import com.ghostchu.peerbanhelper.DownloaderServer;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.PeerBanHelper;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import com.google.gson.JsonObject;

import inet.ipaddr.IPAddress;

import io.javalin.http.Context;

import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Component
public final class AutoRangeBan extends AbstractRuleFeatureModule implements Reloadable {
    @Autowired
    private PeerBanHelper peerBanHelper;
    private int ipv4Prefix;
    private int ipv6Prefix;
    @Autowired
    private JavalinWebContainer webContainer;
    private long banDuration;
    @Autowired
    private DownloaderServer downloaderServer;
    @Autowired
    private BanList banList;

    @Override
    public @NotNull String getName() {
        return "Auto Range Ban";
    }

    @Override
    public @NotNull String getConfigName() {
        return "auto-range-ban";
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public void onEnable() {
        reloadConfig();
        webContainer
                .documentedRoutes()
                .get("/api/modules/" + getConfigName(), this::handleWebAPI, Role.USER_READ);
        Main.getReloadManager().register(this);
    }

    @Override
    public boolean isThreadSafe() {
        return super.isThreadSafe();
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    @ApiOperation(
            summary = "Read automatic range-ban prefix lengths",
            response = Object.class,
            tag = "Rules",
            responseSchema = HandleWebAPIResponseSchema.class)
    private void handleWebAPI(Context ctx) {
        ctx.json(new StdResp(true, null, Map.of("ipv4-prefix", ipv4Prefix, "ipv6-prefix", ipv6Prefix)));
    }

    @Override
    public void onDisable() {
        Main.getReloadManager().unregister(this);
    }

    private void reloadConfig() {
        this.ipv4Prefix = getConfig().getInt("ipv4");
        this.ipv6Prefix = getConfig().getInt("ipv6");
        this.banDuration = getConfig().getLong("ban-duration", 0);
        getCache().invalidateAll();
    }

    @Override
    public @NotNull CheckResult shouldBanPeer(@NotNull Torrent torrent, @NotNull Peer peer, @NotNull Downloader downloader, @NotNull PipelineTask<?> task) {
        if (isHandShaking(peer)) {
            return handshaking();
        }
        StructuredData<String, Object> structuredData = StructuredData.create();
        if (banList.contains(peer.getPeerAddress())) {
            return pass(structuredData.add("endReason", "Peer is already banned"));
        }
        IPAddress peerAddress = peer.getPeerAddress().getAddress().withoutPrefixLength();
        if (peerAddress.isIPv4Convertible()) {
            peerAddress = peerAddress.toIPv4();
        }
        structuredData.add("peerAddress", peerAddress.toCompressedString());
        AtomicReference<CheckResult> reference = new AtomicReference<>(null);
        IPAddress finalPeerAddress = peerAddress;
        task.setComment(false, "Iterating banList for related ban entries.");
        banList.forEach((bannedAddr, bannedMeta) -> {
            if (reference.get() != null) {
                return;
            }
            if (bannedMeta.isBanForDisconnect()) {
                return;
            }
            if (finalPeerAddress.isIPv4() != bannedAddr.isIPv4()) {
                return;
            }
            String addressType = "UNKNOWN";
            IPAddress bannedCidr = bannedAddr;
            if (bannedAddr.isIPv4()) {
                addressType = "IPv4/" + ipv4Prefix;
                bannedCidr = bannedAddr.toPrefixBlock(ipv4Prefix);
            }
            if (bannedAddr.isIPv6()) {
                addressType = "IPv6/" + ipv6Prefix;
                bannedCidr = bannedAddr.toPrefixBlock(ipv6Prefix);
            }
            structuredData.add("addressType", addressType);
            structuredData.add("bannedCidr", bannedCidr.toCompressedString());
            if (bannedCidr.contains(finalPeerAddress)) {
                structuredData.add("relatedBannedAddress", bannedAddr.toCompressedString());
                reference.set(new CheckResult(getClass(), PeerAction.BAN_PERMISSIVE, banDuration, new TranslationComponent(addressType), new TranslationComponent(Lang.ARB_BANNED, finalPeerAddress.toString(),
                        bannedAddr.toString(), bannedCidr.toString(), addressType),
                        structuredData));
            }
        });
        var result = reference.get();
        return Objects.requireNonNullElseGet(result, () -> this.pass(structuredData));
    }



    private static final class HandleWebAPIResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "ipv4-prefix",
                    ApiSchemas.type("integer"),
                    "ipv6-prefix",
                    ApiSchemas.type("integer"));
        }
    }
}
