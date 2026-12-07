package com.ghostchu.peerbanhelper.module.impl.webapi;

import com.ghostchu.peerbanhelper.databasent.table.RuleSubLogEntity;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;

import com.ghostchu.peerbanhelper.databasent.table.RuleSubInfoEntity;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.IPBanRuleUpdateType;
import com.ghostchu.peerbanhelper.module.ModuleManagerImpl;
import com.ghostchu.peerbanhelper.module.impl.rule.IPBlackRuleList;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.SubInfoDTO;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import lombok.extern.slf4j.Slf4j;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;
import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

/**
 * 规则订阅控制器，支持 IP 规则和 PeerName 规则
 * 通过 ?type=ip 或 ?type=peer-name 参数区分
 */
@Slf4j
@Component
public final class RuleSubController extends AbstractFeatureModule {

    @Autowired
    private JavalinWebContainer webContainer;

    @Autowired
    private ModuleManagerImpl moduleManager;

    private IPBlackRuleList ipBlackRuleList;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Rule Subscription";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-rule-subscription";
    }

    @Override
    public void onEnable() {
        // 初始化 IP 规则列表
        moduleManager.getModules().stream()
                .filter(ele -> "ip-address-blocker-rules".equals(ele.getConfigName()))
                .findFirst()
                .ifPresent(
                        ele -> {
                            ipBlackRuleList = (IPBlackRuleList) ele;
                            // 注册路由
                            var routes = webContainer.documentedRoutes();
                            // 查询检查间隔
                            routes.get(
                                    "/api/sub/interval",
                                    this::getCheckInterval,
                                    Role.USER_READ,
                                    ApiDoc.json(
                                                    "Read subscription check interval in"
                                                        + " milliseconds",
                                                    Long.class)
                                            .tag("Subscriptions"));
                            // 修改检查间隔
                            webContainer
                                    .documentedRoutes()
                                    .patch(
                                            "/api/sub/interval",
                                            this::changeCheckInterval,
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Update the IP rule subscription check"
                                                                + " interval",
                                                            Void.class)
                                                    .body(CheckIntervalRequest.class)
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "The check interval could not"
                                                                        + " be updated",
                                                                    false))
                                                    .tag("Subscriptions"));
                            routes
                                    // 新增订阅规则
                                    .put(
                                            "/api/sub/rule",
                                            ctx -> save(ctx, null, true),
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Create a subscription and fetch its"
                                                                + " rules",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .body(
                                                            s ->
                                                                    ApiSchemas.required(
                                                                            "ruleId",
                                                                            ApiSchemas.type(
                                                                                    "string"),
                                                                            "ruleName",
                                                                            ApiSchemas.type(
                                                                                    "string"),
                                                                            "subUrl",
                                                                            ApiSchemas.type(
                                                                                    "string")))
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Invalid or duplicate"
                                                                        + " subscription, or"
                                                                        + " fetching failed.",
                                                                    Void.class)))
                                    // 更新订阅规则
                                    .post(
                                            "/api/sub/rule/{ruleId}/update",
                                            ctx -> ctx.json(update(ctx, ctx.pathParam("ruleId"))),
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Manually refresh subscription rules",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .description(
                                                            "Inspect success and message for fetch"
                                                                + " failures, including HTTP 200"
                                                                + " responses."))
                                    // 查询订阅规则
                                    .get(
                                            "/api/sub/rule/{ruleId}",
                                            ctx -> ctx.json(get(ctx, ctx.pathParam("ruleId"))),
                                            Role.USER_READ,
                                            ApiDoc.json(
                                                            "Read a subscription",
                                                            RuleSubInfoEntity.class).nullablePayload()
                                                    .tag("Subscriptions")
                                                    .description(
                                                            "Unknown identifiers return null"
                                                                + " data."))
                                    // 修改订阅规则
                                    .post(
                                            "/api/sub/rule/{ruleId}",
                                            ctx -> save(ctx, ctx.pathParam("ruleId"), false),
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Update subscription metadata and fetch"
                                                                + " rules",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .body(
                                                            s ->
                                                                    ApiSchemas.object(
                                                                            "ruleName",
                                                                            ApiSchemas.type(
                                                                                    "string"),
                                                                            "subUrl",
                                                                            ApiSchemas.type(
                                                                                    "string")))
                                                    .description(
                                                            "Omitted ruleName and subUrl preserve"
                                                                + " their existing values.")
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Invalid subscription or"
                                                                        + " fetching failed.",
                                                                    Void.class)))
                                    // 删除订阅规则
                                    .delete(
                                            "/api/sub/rule/{ruleId}",
                                            this::delete,
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Delete a subscription and its active"
                                                                + " matchers",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Subscription not found.",
                                                                    Void.class)))
                                    // 启用/禁用订阅规则
                                    .patch(
                                            "/api/sub/rule/{ruleId}",
                                            this::switcher,
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Enable or disable a subscription",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .body(
                                                            s ->
                                                                    ApiSchemas.required(
                                                                            "enabled",
                                                                            ApiSchemas.type(
                                                                                    "boolean")))
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Invalid body or subscription"
                                                                        + " not found.",
                                                                    Void.class)))
                                    // 查询订阅规则列表
                                    .get(
                                            "/api/sub/rules",
                                            ctx -> ctx.json(list(ctx)),
                                            Role.USER_READ,
                                            ApiDoc.list(
                                                            "List subscriptions",
                                                            RuleSubInfoEntity.class)
                                                    .tag("Subscriptions"))
                                    // 手动更新全部订阅规则
                                    .post(
                                            "/api/sub/rules/update",
                                            ctx -> ctx.json(updateAll(ctx)),
                                            Role.USER_WRITE,
                                            ApiDoc.json(
                                                            "Manually refresh subscription rules",
                                                            Void.class)
                                                    .tag("Subscriptions")
                                                    .description(
                                                            "Inspect success and message for fetch"
                                                                + " failures, including HTTP 200"
                                                                + " responses."))
                                    // 查询全部订阅规则更新日志
                                    .get(
                                            "/api/sub/logs",
                                            ctx -> logs(ctx, null),
                                            Role.USER_READ,
                                            ApiDoc.paged(
                                                            "Read subscription update logs",
                                                            RuleSubLogEntity.class)
                                                    .tag("Subscriptions")
                                                    .query(ApiDoc.Query.PAGE)
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Invalid log query.",
                                                                    Void.class)))
                                    // 查询订阅规则更新日志
                                    .get(
                                            "/api/sub/logs/{ruleId}",
                                            ctx -> logs(ctx, ctx.pathParam("ruleId")),
                                            Role.USER_READ,
                                            ApiDoc.paged(
                                                            "Read subscription update logs",
                                                            RuleSubLogEntity.class)
                                                    .tag("Subscriptions")
                                                    .query(ApiDoc.Query.PAGE)
                                                    .errors(
                                                            new ApiDoc.ErrorResponse(
                                                                    400,
                                                                    "Invalid log query.",
                                                                    Void.class)));
                        });
    }

    @Override
    public void onDisable() {
    }

    /**
     * 查询检查间隔
     */
    private void getCheckInterval(Context ctx) {
        ctx.json(new StdResp(true, tl(locale(ctx), Lang.IP_BAN_RULE_CHECK_INTERVAL_QUERY_SUCCESS), ipBlackRuleList.getCheckInterval()));
    }

    /**
     * 修改检查间隔
     */
    private void changeCheckInterval(Context ctx) {
        try {
            long interval = JsonUtil.readObject(ctx.body()).get("checkInterval").getAsLong();
            ipBlackRuleList.changeCheckInterval(interval);
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.IP_BAN_RULE_CHECK_INTERVAL_UPDATED), null));
        } catch (Exception e) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_CHECK_INTERVAL_WRONG_PARAM), null));
        }
    }

    public record CheckIntervalRequest(
            @ApiField(value = "Positive delay in milliseconds between IP rule subscription checks", required = true)
            long checkInterval
    ) {
    }

    /**
     * 查询订阅规则日志
     */
    private void logs(Context ctx, String ruleId) {
        try {
            Pageable pageable = new Pageable(ctx);
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.IP_BAN_RULE_LOG_QUERY_SUCCESS), PBHPage.from(ipBlackRuleList.queryRuleSubLogs(ruleId, pageable))));
        } catch (Exception e) {
            ctx.status(HttpStatus.BAD_REQUEST);
            log.error(tlUI(Lang.IP_BAN_RULE_LOG_QUERY_ERROR), e);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_LOG_QUERY_WRONG_PARAM), null));
        }
    }

    /**
     * 手动更新全部订阅规则
     */
    private StdResp updateAll(Context ctx) {
        String locale = locale(ctx);
        AtomicReference<StdResp> result = new AtomicReference<>();
        ipBlackRuleList.getRuleSubsConfig().getKeys(false).stream()
                .map(k -> updateIpRule(locale, k))
                .filter(ele -> !ele.success())
                .findFirst()
                .ifPresentOrElse(result::set, () ->
                        result.set(new StdResp(true, tl(locale, Lang.IP_BAN_RULE_ALL_UPDATED), null)));

        return result.get();
    }

    /**
     * 手动更新订阅规则
     */
    private StdResp update(Context ctx, String ruleId) {
        String locale = locale(ctx);
        return updateIpRule(locale, ruleId);
    }

    private StdResp updateIpRule(String locale, String ruleId) {
        if (ruleId == null || ruleId.isEmpty()) {
            return new StdResp(false, tlUI(Lang.IP_BAN_RULE_NO_ID), null);
        }
        ConfigurationSection configurationSection = ipBlackRuleList.getRuleSubsConfig().getConfigurationSection(ruleId);
        if (null == configurationSection) {
            return new StdResp(false, tlUI(Lang.IP_BAN_RULE_CANT_FIND, ruleId), null);
        }
        return ipBlackRuleList.updateRule(locale, configurationSection, IPBanRuleUpdateType.MANUAL);
    }

    /**
     * 启用/禁用订阅规则
     */
    private void switcher(Context ctx) throws IOException {
        String ruleId = ctx.pathParam("ruleId");
        boolean enabled;
        try {
            enabled = JsonUtil.readObject(ctx.body()).get("enabled").getAsBoolean();
        } catch (Exception e) {
            ctx.status(HttpStatus.BAD_REQUEST);

            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_ENABLED_WRONG_PARAM), null));
            return;
        }

        switchIpRule(ctx, ruleId, enabled);

    }

    private void switchIpRule(Context ctx, String ruleId, boolean enabled) throws IOException {
        RuleSubInfoEntity ruleSubInfo = ipBlackRuleList.getRuleSubInfo(ruleId);
        if (null == ruleSubInfo) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_CANT_FIND, ruleId), null));
            return;
        }
        String msg = tl(locale(ctx), (enabled ? Lang.IP_BAN_RULE_ENABLED : Lang.IP_BAN_RULE_DISABLED), ruleSubInfo.getRuleName());
        if (enabled != ruleSubInfo.isEnabled()) {
            ConfigurationSection configurationSection = ipBlackRuleList.saveRuleSubInfo(new RuleSubInfoEntity(ruleId, enabled, ruleSubInfo.getRuleName(), ruleSubInfo.getSubUrl(), OffsetDateTime.now(), 0));
            ipBlackRuleList.updateRule(locale(ctx), configurationSection, IPBanRuleUpdateType.MANUAL);
            log.info(msg);
            ctx.json(new StdResp(true, msg, null));
        } else {
            ctx.json(new StdResp(false, msg, null));
        }
    }

    /**
     * 删除订阅规则
     */
    private void delete(Context ctx) throws IOException {
        String ruleId = ctx.pathParam("ruleId");
        deleteIpRule(ctx, ruleId);
    }

    private void deleteIpRule(Context ctx, String ruleId) throws IOException {
        RuleSubInfoEntity ruleSubInfo = ipBlackRuleList.getRuleSubInfo(ruleId);
        if (null == ruleSubInfo) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_CANT_FIND, ruleId), null));
            return;
        }
        ipBlackRuleList.deleteRuleSubInfo(ruleId);
        ipBlackRuleList.getIpBanMatchers().removeIf(ele -> ele.getRuleId().equals(ruleId));
        String msg = tl(locale(ctx), Lang.IP_BAN_RULE_DELETED, ruleSubInfo.getRuleName());
        log.info(msg);
        ctx.json(new StdResp(true, msg, null));
    }

    /**
     * 保存订阅规则（新增/修改）
     */
    private void save(Context ctx, String ruleId, boolean isAdd) throws IOException {
        saveIpRule(ctx, ruleId, isAdd);
    }

    private void saveIpRule(Context ctx, String ruleId, boolean isAdd) throws IOException {
        SubInfoDTO subInfoDTO = ctx.bodyValidator(SubInfoDTO.class).get();
        if (isAdd) {
            ruleId = subInfoDTO.ruleId();
        }
        if (ruleId == null || ruleId.isEmpty()) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_NO_ID), null));
            return;
        }
        RuleSubInfoEntity ruleSubInfo = ipBlackRuleList.getRuleSubInfo(ruleId);
        if (isAdd && ruleSubInfo != null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_ID_CONFLICT, ruleId), null));
            return;
        }
        if (!isAdd && ruleSubInfo == null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_CANT_FIND, ruleId), null));
            return;
        }
        String ruleName = subInfoDTO.ruleName();
        String subUrl = subInfoDTO.subUrl();
        if (isAdd) {
            if (ruleName == null || subUrl == null || ruleName.isEmpty() || subUrl.isEmpty()) {
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.json(new StdResp(false, tlUI(Lang.IP_BAN_RULE_PARAM_WRONG), null));
                return;
            }
        } else {
            if (ruleName == null) {
                ruleName = ruleSubInfo.getRuleName();
            }
            if (subUrl == null) {
                subUrl = ruleSubInfo.getSubUrl();
            }
        }
        if (ruleName.contains(".")) {
            throw new IllegalArgumentException("Illegal character (.) in name: " + ruleName);
        }
        ConfigurationSection configurationSection = ipBlackRuleList.saveRuleSubInfo(new RuleSubInfoEntity(ruleId, isAdd || ruleSubInfo.isEnabled(), ruleName, subUrl, TimeUtil.zeroOffsetDateTime, 0));
        assert configurationSection != null;
        try {
            StdResp msg = ipBlackRuleList.updateRule(locale(ctx), configurationSection, IPBanRuleUpdateType.MANUAL);
            if (!msg.success()) {
                ctx.status(HttpStatus.BAD_REQUEST);
                ctx.json(msg);
                return;
            }
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.IP_BAN_RULE_SAVED), null));
        } catch (Exception e) {
            if (isAdd) {
                ipBlackRuleList.deleteRuleSubInfo(ruleId);
            } else {
                ipBlackRuleList.saveRuleSubInfo(ruleSubInfo);
            }
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.IP_BAN_RULE_URL_WRONG, ruleName), null));
            log.error("Unable to retrieve the sub from given URL", e);
        }
    }

    /**
     * 查询订阅规则
     */
    private StdResp get(Context ctx, String ruleId) {
        String locale = locale(ctx);
        return new StdResp(true, tl(locale, Lang.IP_BAN_RULE_INFO_QUERY_SUCCESS), ipBlackRuleList.getRuleSubInfo(ruleId));
    }

    /**
     * 查询订阅规则列表
     */
    private StdResp list(Context ctx) {
        String locale = locale(ctx);
        List<String> keys = ipBlackRuleList.getRuleSubsConfig().getKeys(false).stream().toList();
        List<RuleSubInfoEntity> data = new ArrayList<>(keys.size());
        for (String s : keys) {
            data.add(ipBlackRuleList.getRuleSubInfo(s));
        }
        return new StdResp(true, tl(locale, Lang.IP_BAN_RULE_INFO_QUERY_SUCCESS), data);
    }
}
