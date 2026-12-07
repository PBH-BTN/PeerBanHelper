package com.ghostchu.peerbanhelper.module.impl.webapi;

import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;

import com.ghostchu.peerbanhelper.databasent.service.AlertService;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.AlertDTO;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

@Component
public final class PBHAlertController extends AbstractFeatureModule {
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private AlertService alertDao;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Alerts";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-alerts";
    }

    @Override
    public void onEnable() {
        webContainer
                .documentedRoutes()
                .get(
                        "/api/alerts",
                        this::handleListing,
                        Role.USER_READ,
                        ApiDoc.list("List unread alerts", AlertDTO.class).tag("Alerts"))
                .patch(
                        "/api/alert/{id}/dismiss",
                        this::handleRead,
                        Role.USER_WRITE,
                        ApiDoc.json("Mark an alert as read", Void.class)
                                .tag("Alerts")
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                404,
                                                "Alert does not exist or has expired.",
                                                Void.class)))
                .post(
                        "/api/alert/dismissAll",
                        this::handleAllRead,
                        Role.USER_WRITE,
                        ApiDoc.json("Mark all alerts as read", Void.class).tag("Alerts"))
                .delete(
                        "/api/alert/{id}",
                        this::handleDelete,
                        Role.USER_WRITE,
                        ApiDoc.json("Delete an alert", Void.class).tag("Alerts"));
    }

    private void handleAllRead(Context context) {
        alertDao.markAllAsRead();
        context.json(new StdResp(true, "OK!", null));
    }


    private void handleListing(Context ctx) {
        ctx.status(200);
        ctx.json(new StdResp(true, null, alertDao.getUnreadAlerts()
                .stream()
                .map(alert -> new AlertDTO(
                        alert.getId(),
                        alert.getCreateAt(),
                        alert.getReadAt(),
                        alert.getLevel(),
                        alert.getIdentifier(),
                        tl(locale(ctx), alert.getTitle()),
                        tl(locale(ctx), alert.getContent())
                ))
                .toList()
        ));
    }

    private void handleRead(Context ctx) {
        var id = Long.parseLong(ctx.pathParam("id"));
        var entity = alertDao.getById(id);
        if (entity == null) {
            ctx.status(404);
            ctx.json(new StdResp(false, "Alert not exists or expired", null));
            return;
        }
        entity.setReadAt(OffsetDateTime.now());
        alertDao.saveOrUpdate(entity);
        ctx.status(200);
        ctx.json(new StdResp(true, "OK", null));
    }

    private void handleDelete(Context ctx) {
        alertDao.removeById(Long.parseLong(ctx.pathParam("id")));
        ctx.status(200);
        ctx.json(new StdResp(true, "OK", null));
    }


    @Override
    public void onDisable() {

    }
}