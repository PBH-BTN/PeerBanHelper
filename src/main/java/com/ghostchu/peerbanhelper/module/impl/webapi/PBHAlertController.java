package com.ghostchu.peerbanhelper.module.impl.webapi;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

import com.ghostchu.peerbanhelper.databasent.service.AlertService;
import com.ghostchu.peerbanhelper.databasent.table.AlertEntity;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.AlertDTO;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiError;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;

import io.javalin.http.Context;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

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
                .get("/api/alerts", this::handleListing, Role.USER_READ)
                .patch("/api/alert/{id}/dismiss", this::handleRead, Role.USER_WRITE)
                .post("/api/alert/dismissAll", this::handleAllRead, Role.USER_WRITE)
                .delete("/api/alert/{id}", this::handleDelete, Role.USER_WRITE);
    }

    @ApiOperation(summary = "Mark all alerts as read", tag = "Alerts")
    private void handleAllRead(Context context) {
        alertDao.markAllAsRead();
        context.json(new StdResp(true, "OK!", null));
    }


    @ApiOperation(
            summary = "List unread alerts",
            response = AlertDTO.class,
            container = ApiOperation.Container.LIST,
            tag = "Alerts")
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

    @ApiOperation(
            summary = "Mark an alert as read",
            tag = "Alerts",
            errors = {
                @ApiError(
                        status = 404,
                        description = "Alert does not exist or has expired.",
                        payload = Void.class)
            })
    private void handleRead(Context ctx) {
        var id = Long.parseLong(ctx.pathParam("id"));
        boolean updated = alertDao.lambdaUpdate().eq(AlertEntity::getId, id)
                .set(AlertEntity::getReadAt, OffsetDateTime.now()).update();
        if (!updated) {
            ctx.status(404);
            ctx.json(new StdResp(false, "Alert not exists or expired", null));
            return;
        }
        ctx.status(200);
        ctx.json(new StdResp(true, "OK", null));
    }

    @ApiOperation(summary = "Delete an alert", tag = "Alerts")
    private void handleDelete(Context ctx) {
        alertDao.removeById(Long.parseLong(ctx.pathParam("id")));
        ctx.status(200);
        ctx.json(new StdResp(true, "OK", null));
    }


    @Override
    public void onDisable() {

    }
}