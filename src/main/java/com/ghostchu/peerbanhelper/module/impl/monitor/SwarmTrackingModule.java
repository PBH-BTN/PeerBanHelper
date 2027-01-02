package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.TrackedSwarmService;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.backgroundtask.BackgroundTaskManager;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.peerbanhelper.util.query.Orderable;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonObject;

import io.javalin.http.Context;
import io.sentry.Sentry;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
@Component

public final class SwarmTrackingModule extends AbstractFeatureModule implements BatchMonitorFeatureModule {
    @Autowired
    private TrackedSwarmService trackedSwarmDao;
    @Autowired
    private JavalinWebContainer javalinWebContainer;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;
    private ScheduledFuture<?> cleanupTask;
    @Getter
    private volatile boolean trackingActive;

    public record TrackingStateChanged(boolean enabled) {
    }


    /**
     * 如果返回 false，则不初始化任何配置文件相关对象
     *
     * @return 是否支持使用配置文件进行配置
     */
    @Override
    public boolean isConfigurable() {
        return true;
    }

    /**
     * 获取功能模块的人类可读名称
     *
     * @return 模块可读名称
     */
    @Override
    public @NotNull String getName() {
        return "Swarm Tracking Module";
    }

    /**
     * 获取功能模块的内部配置键名
     *
     * @return 配置键名
     */
    @Override
    public @NotNull String getConfigName() {
        return "peer-analyse-service.swarm-tracking";
    }

    /**
     * 功能模块启用回调
     */
    @Override
    public void onEnable() {
        Main.getEventBus().register(this);
        javalinWebContainer
                .documentedRoutes()
                .get("/api/modules/swarm-tracking", this::handleWebAPI, Role.USER_READ);
        javalinWebContainer
                .documentedRoutes()
                .get("/api/modules/swarm-tracking/details", this::handleDetails, Role.USER_READ);
        trackedSwarmDao.resetTable();
        registerScheduledTask(
                this::flushScheduled,
                0,
                getConfig().getLong("data-flush-interval"),
                TimeUnit.MILLISECONDS);
        long dataCleanupInterval = getConfig().getLong("data-cleanup-interval", 259200000L);
        if (dataCleanupInterval > 0) {
            this.cleanupTask = CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(
                    this::cleanup,
                    dataCleanupInterval,
                    dataCleanupInterval,
                    TimeUnit.MILLISECONDS);
        }
        trackingActive = true;
        Main.getEventBus().post(new TrackingStateChanged(true));
    }

    private void flushScheduled() {
        try {
            trackedSwarmDao.flushAll();
        } catch (Throwable throwable) {
            log.error("Failed to flush swarm tracking data", throwable);
            Sentry.captureException(throwable);
        }
    }

    private void cleanup() {
        try {
            long dataRetentionTime = getConfig().getLong("data-retention-time", 259200000L);
            if (dataRetentionTime <= 0) {
                return;
            }
            backgroundTaskManager.addTaskAsync(new FunctionalBackgroundTask(
                    new TranslationComponent(Lang.MODULE_SWARM_TRACKING_DELETING_EXPIRED_DATA),
                    (_, _) -> {
                        log.info(tlUI(Lang.SWARM_TRACKING_SERVICE_CLEANING_UP));
                        OffsetDateTime beforeAt = OffsetDateTime.now().minus(dataRetentionTime, ChronoUnit.MILLIS);
                        long deleted = trackedSwarmDao.cleanup(beforeAt);
                        log.info(tlUI(Lang.SWARM_TRACKING_SERVICE_CLEANED_UP, deleted));
                    }
            )).join();
        } catch (Throwable throwable) {
            log.error("Unable to complete scheduled tasks", throwable);
            Sentry.captureException(throwable);
        }
    }

    @ApiOperation(
            summary = "Read tracked swarm records",
            response = TrackedSwarmEntity.class,
            container = ApiOperation.Container.PAGE,
            tag = "Monitoring",
            query = {ApiDoc.Query.PAGE, ApiDoc.Query.ORDER_BY})
    private void handleDetails(@NotNull Context context) {
        Pageable pageable = new Pageable(context);
        var page = trackedSwarmDao.page(pageable.toPage(), new Orderable(Map.of(), context).apply(new QueryWrapper<>()));
        context.json(new StdResp(true, null, PBHPage.from(page)));
    }

    @ApiOperation(
            summary = "Read tracked swarm size",
            kind = ApiDoc.ResponseKind.RAW,
            mediaType = "application/json",
            response = Object.class,
            tag = "Monitoring",
            responseSchema = HandleWebAPIResponseSchema.class,
            description = "This endpoint returns a bare JSON object, without the StdResp envelope.")
    private void handleWebAPI(@NotNull Context context) {
        Map<String, Object> response = new HashMap<>();
        response.put("trackedSwarmSize", trackedSwarmDao.count());
        context.json(response);
    }

    /**
     * 功能模块禁用回调
     */
    @Override
    public void onDisable() {
        trackingActive = false;
        Main.getEventBus().post(new TrackingStateChanged(false));
        Main.getEventBus().unregister(this);
        if (cleanupTask != null) {
            cleanupTask.cancel(false);
            cleanupTask = null;
        }
        try {
            trackedSwarmDao.closeCache();
        } catch (Exception e) {
            log.warn("Unable to close tracked swarm cache instance", e);
        }
    }

    @Override
    public void onPeersRetrieved(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull List<? extends Peer> peers, @NotNull PipelineTask<?> task) {
        try {
            for (Peer peer : peers) {
                if (peer.isHandshaking()) continue;
                task.setComment(true, "Sync Peers data with DB, flush to disk if needed.");
                trackedSwarmDao.syncPeers(downloader, torrent, peer);
            }
        } catch (ExecutionException e) {
            Sentry.captureException(e);
            log.error("Unable update tracked peers in SQLite temporary table", e);
        }
    }



    private static final class HandleWebAPIResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object("trackedSwarmSize", ApiSchemas.type("integer"));
        }
    }
}
