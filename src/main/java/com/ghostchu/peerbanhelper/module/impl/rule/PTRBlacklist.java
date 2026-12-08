package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.dns.DNSLookup;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.util.rule.Rule;
import com.ghostchu.peerbanhelper.util.rule.RuleMatchResult;
import com.ghostchu.peerbanhelper.util.rule.RuleParser;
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

import io.javalin.http.Context;
import io.sentry.Sentry;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public final class PTRBlacklist extends AbstractRuleFeatureModule implements Reloadable {
    private List<Rule> ptrRules;
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private DNSLookup dnsLookup;
    private long banDuration;
    @Autowired
    private Laboratory laboratory;

    @Override
    public @NotNull String getName() {
        return "PTR Blacklist";
    }

    @Override
    public @NotNull String getConfigName() {
        return "ptr-blacklist";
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
        return true;
    }

    @ApiOperation(
            summary = "Read printable ptr-blacklist rules",
            response = Object.class,
            tag = "Rules",
            responseSchema = HandleWebAPIResponseSchema.class)
    private void handleWebAPI(Context ctx) {
        String locale = locale(ctx);
        ctx.json(new StdResp(true, null, Map.of("ptr-rules", ptrRules.stream().map(r -> r.toPrintableText(locale)).toList())));
    }

    @Override
    public void onDisable() {
        Main.getReloadManager().unregister(this);
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    public void reloadConfig() {
        this.banDuration = getConfig().getLong("ban-duration", 0);
        this.ptrRules = RuleParser.parse(getConfig().getStringList("ptr-rules"));
        getCache().invalidateAll();
    }

    @Override
    public @NotNull CheckResult shouldBanPeer(@NotNull Torrent torrent, @NotNull Peer peer, @NotNull Downloader downloader, @NotNull PipelineTask<?> task) {
        if (isHandShaking(peer)) {
            return handshaking();
        }
        var reverseDnsLookupString = peer.getPeerAddress().getAddress().toReverseDNSLookupString();
        return getCache().readCache(this, reverseDnsLookupString, () -> {
            Optional<String> ptr;
//            if (laboratory.isExperimentActivated(Experiments.DNSJAVA.getExperiment())) {
            try {
                task.setComment(true, "Running PTR dns lookup for: " + peer.getPeerAddress());
                ptr = dnsLookup.ptr(reverseDnsLookupString).get(3, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                ptr = Optional.empty();
                Sentry.captureException(e);
            }
//            } else {
//                try {
//                    ptr = Optional.ofNullable(InetAddress.getByName(peer.getPeerAddress().getIp()).getHostName());
//                } catch (UnknownHostException e) {
//                    ptr = Optional.empty();
//                }
//            }
            if (ptr.isPresent()) {
                task.setComment(false, "Running rule matching...");
                RuleMatchResult matchResult = RuleParser.matchRule(ptrRules, ptr.get());
                if (matchResult.hit()) {
                    return new CheckResult(getClass(), PeerAction.BAN, banDuration, matchResult.rule().matcherName(),
                            new TranslationComponent(Lang.MODULE_PTR_MATCH_PTR_RULE, matchResult.rule().matcherName()),
                            StructuredData.create().add("rule", matchResult.rule().metadata()));
                }
            }
            return pass(StructuredData.create().add("endReason", "No matching rules found").add("ptr", ptr.orElse(null)));
        }, true);
    }


    private static final class HandleWebAPIResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object("ptr-rules", ApiSchemas.array(ApiSchemas.type("string")));
        }
    }
}
