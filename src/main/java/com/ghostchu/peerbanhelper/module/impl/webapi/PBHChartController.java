package com.ghostchu.peerbanhelper.module.impl.webapi;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.databasent.dto.ClientAnalyseResult;
import com.ghostchu.peerbanhelper.databasent.dto.TrafficDataComputed;
import com.ghostchu.peerbanhelper.databasent.service.HistoryService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.TrafficJournalService;
import com.ghostchu.peerbanhelper.databasent.table.HistoryEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PeerConnectionExtensionsDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PeerConnectionMetricsDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.SimpleOffsetDateTimeIntKVDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.SimpleStringIntKVDTO;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.WebUtil;
import com.ghostchu.peerbanhelper.util.ipdb.IPDB;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.query.Orderable;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiParameter;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonObject;

import io.javalin.http.Context;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@Slf4j
public final class PBHChartController extends AbstractFeatureModule {
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private PeerRecordService peerRecordService;
    @Autowired
    private HistoryService historyService;
    @Autowired
    private TrafficJournalService trafficJournalDao;
    @Autowired
    private IPDBManager iPDBManager;
    @Autowired
    private PeerConnectionMetricsService peerConnectionMetricDao;
    @Autowired
    private PeerConnectionExtensionsService peerConnectionExtensionsDao;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Charts";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-charts";
    }

    @Override
    public void onEnable() {
        webContainer
                .documentedRoutes()
                .get("/api/chart/geoIpInfo", this::handleGeoIP, Role.USER_READ, Role.PBH_PLUS)
                .get("/api/chart/trend", this::handlePeerTrends, Role.USER_READ, Role.PBH_PLUS)
                .get(
                        "/api/chart/traffic",
                        this::handleTrafficClassic,
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/chart/sessionBetween",
                        this::handleSessionBetween,
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/chart/sessionDayBucket",
                        this::handleSessionDayBucket,
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/chart/sessionAnalyse",
                        this::handleSessionAnalyse,
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/chart/extensionAnalyse",
                        this::handleExtensionAnalyse,
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/chart/clientAnalyse",
                        this::handleClientAnalyse,
                        Role.USER_READ,
                        Role.PBH_PLUS);
    }

    @ApiOperation(
            summary = "Aggregate client traffic and connections",
            response = ClientAnalyseResult.class,
            container = ApiOperation.Container.PAGE,
            tag = "Charts",
            query = {ApiDoc.Query.PAGE, ApiDoc.Query.ORDER_BY},
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleClientAnalyse(@NotNull Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        var downloader = ctx.queryParam("downloader");
        Pageable pageable = new Pageable(ctx);
        Orderable orderable = new Orderable(Map.of("uploaded", false), ctx);
        var dtoPage = peerRecordService.queryClientAnalyse(pageable.toPage(), timeQueryModel.startAt(), timeQueryModel.endAt(), downloader, orderable.generateOrderBy());
        ctx.json(new StdResp(true, null, PBHPage.from(dtoPage)));
    }


    @ApiOperation(
            summary = "Read connection metrics over time",
            response = PeerConnectionMetricsDTO.class,
            container = ApiOperation.Container.LIST,
            tag = "Charts",
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleSessionAnalyse(@NotNull Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        var downloader = ctx.queryParam("downloader");
        var data = peerConnectionMetricDao.getMetricsSince(timeQueryModel.startAt(), timeQueryModel.endAt(), downloader);
        ctx.json(new StdResp(true, null, data));
    }

    @ApiOperation(
            summary = "Read peer connection extension support metrics over time",
            response = PeerConnectionExtensionsDTO.class,
            container = ApiOperation.Container.LIST,
            tag = "Charts",
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleExtensionAnalyse(@NotNull Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        var downloader = ctx.queryParam("downloader");
        var data = peerConnectionExtensionsDao.getExtensionsSince(timeQueryModel.startAt(), timeQueryModel.endAt(), downloader);
        ctx.json(new StdResp(true, null, data));
    }

    @ApiOperation(
            summary = "Count sessions overlapping a time range",
            response = Long.class,
            tag = "Charts",
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleSessionBetween(@NotNull Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        String downloader = ctx.queryParam("downloader");
        if (downloader != null && downloader.isBlank()) {
            downloader = null;
        }
        // 从 startAt 到 endAt，每天的开始时间戳
        ctx.json(new StdResp(true, null, peerRecordService.sessionBetween(downloader, timeQueryModel.startAt(), timeQueryModel.endAt())));
    }

    @ApiOperation(
            summary = "Read daily total and incoming session counts",
            response = PBHChartController.SessionDayBucketDTO.class,
            container = ApiOperation.Container.LIST,
            tag = "Charts",
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleSessionDayBucket(@NotNull Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        String downloader = ctx.queryParam("downloader");
        long startAtTs = timeQueryModel.startAt().toInstant().toEpochMilli();
        long endAtTs = timeQueryModel.endAt().toInstant().toEpochMilli();
        Map<Long, SessionTimeRangeCounter> sessionDayBucket = new LinkedHashMap<>();

        List<PeerRecordEntity> peerRecords = peerRecordService.getRecordsBetween(timeQueryModel.startAt(), timeQueryModel.endAt(), downloader);
        ZoneId systemZone = ZoneId.systemDefault();
        // 生成按日时间戳的桶，并填充数据
        for (PeerRecordEntity record : peerRecords) {
            LocalDate firstDate = TimeUtil.getStartOfToday(record.getFirstTimeSeen()).toLocalDate();
            LocalDate lastDate = TimeUtil.getStartOfToday(record.getLastTimeSeen()).toLocalDate();
            for (LocalDate date = firstDate; !date.isAfter(lastDate); date = date.plusDays(1)) {
                long day = date.atStartOfDay(systemZone).toInstant().toEpochMilli();
                if (day < startAtTs || day > endAtTs) {
                    continue;
                }
                SessionTimeRangeCounter counter = sessionDayBucket.computeIfAbsent(day, k -> new SessionTimeRangeCounter());
                counter.getTotal().incrementAndGet();
                if ((record.getLastFlags() != null && !record.getLastFlags().isBlank()) && !new PeerFlag(record.getLastFlags()).isLocalConnection()) {
                    counter.getIncoming().incrementAndGet();
                }
            }
        }
        ctx.json(new StdResp(true, null, sessionDayBucket.entrySet().stream()
                .map(e -> new SessionDayBucketDTO(e.getKey(), e.getValue().total.intValue(), e.getValue().incoming.intValue()))
                .sorted(Comparator.comparingLong(SessionDayBucketDTO::key))
                .toList()));
    }

    public record SessionDayBucketDTO(long key, long total, long incoming) {

    }

    private static class SessionTimeRangeCounter {
        @Getter
        private final AtomicInteger total = new AtomicInteger(0);
        @Getter
        private final AtomicInteger incoming = new AtomicInteger(0);
    }

    @ApiOperation(
            summary = "Read daily uploaded and downloaded traffic",
            response = TrafficDataComputed.class,
            container = ApiOperation.Container.LIST,
            tag = "Charts",
            timeRange = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handleTrafficClassic(Context ctx) {
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        String downloader = ctx.queryParam("downloader");
        var records = trafficJournalDao.getDayOffsetData(downloader,
                timeQueryModel.startAt(),
                timeQueryModel.endAt());

        // 按天分组,累加每天的流量数据（TrafficDataComputed中的值已经是增量，需要求和）
        Map<OffsetDateTime, TrafficDataComputed> mergedData = new java.util.HashMap<>();

        for (TrafficDataComputed record : records) {
            OffsetDateTime ts = record.getTimestamp();
            OffsetDateTime dayStart = TimeUtil.getStartOfToday(ts);

            mergedData.compute(dayStart, (key, existing) -> {
                if (existing == null) {
                    return new TrafficDataComputed(
                            key,
                            record.getDataOverallUploaded(),
                            record.getDataOverallDownloaded()
                    );
                } else {
                    // 累加每小时的流量增量
                    existing.setDataOverallUploaded(existing.getDataOverallUploaded() + record.getDataOverallUploaded());
                    existing.setDataOverallDownloaded(existing.getDataOverallDownloaded() + record.getDataOverallDownloaded());
                    return existing;
                }
            });
        }

        List<TrafficDataComputed> mergedRecords = new ArrayList<>(mergedData.values());
        mergedRecords.sort(Comparator.comparing(TrafficDataComputed::getTimestamp));

        ctx.json(new StdResp(true, null, mergedRecords));
    }

    @ApiOperation(
            summary = "Read daily connected and banned peer trends",
            response = Object.class,
            tag = "Charts",
            timeRange = true,
            responseSchema = HandlePeerTrendsResponseSchema.class,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class)
            })
    private void handlePeerTrends(Context ctx) {
        var downloader = ctx.queryParam("downloader");
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        Map<OffsetDateTime, AtomicInteger> connectedPeerTrends = new ConcurrentHashMap<>();
        Map<OffsetDateTime, AtomicInteger> bannedPeerTrends = new ConcurrentHashMap<>();

        var queryConnected = Wrappers.<PeerRecordEntity>lambdaQuery()
                .select(PeerRecordEntity::getId, PeerRecordEntity::getLastTimeSeen)
                .ge(PeerRecordEntity::getLastTimeSeen, timeQueryModel.startAt())
                .le(PeerRecordEntity::getLastTimeSeen, timeQueryModel.endAt());
        var queryBanned = Wrappers.<HistoryEntity>lambdaQuery()
                .select(HistoryEntity::getId, HistoryEntity::getBanAt)
                .ge(HistoryEntity::getBanAt, timeQueryModel.startAt())
                .le(HistoryEntity::getBanAt, timeQueryModel.endAt());

        if (downloader != null && !downloader.isBlank()) {
            queryConnected.eq(PeerRecordEntity::getDownloader, downloader);
            queryBanned.eq(HistoryEntity::getDownloader, downloader);
        }

        peerRecordService.list(queryConnected).forEach(entity -> {
            var startOfDay = TimeUtil.getStartOfToday(entity.getLastTimeSeen());
            connectedPeerTrends.computeIfAbsent(startOfDay, k -> new AtomicInteger()).addAndGet(1);
        });

        historyService.list(queryBanned).forEach(entity -> {
            var startOfDay = TimeUtil.getStartOfToday(entity.getBanAt());
            bannedPeerTrends.computeIfAbsent(startOfDay, k -> new AtomicInteger()).addAndGet(1);
        });

        ctx.json(new StdResp(true, null, Map.of(
                "connectedPeersTrend", connectedPeerTrends.entrySet().stream()
                        .map((e) -> new SimpleOffsetDateTimeIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted(Comparator.comparing(SimpleOffsetDateTimeIntKVDTO::key))
                        .toList(),
                "bannedPeersTrend", bannedPeerTrends.entrySet().stream()
                        .map((e) -> new SimpleOffsetDateTimeIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted(Comparator.comparing(SimpleOffsetDateTimeIntKVDTO::key))
                        .toList()
        )));
    }

    @ApiOperation(
            summary = "Aggregate peer geography and ISP counts",
            response = Object.class,
            tag = "Charts",
            timeRange = true,
            responseSchema = HandleGeoIPResponseSchema.class,
            description = "Returns success=false and null data if the IP database is unavailable.",
            nullablePayload = true,
            parameters = {
                @ApiParameter(
                        name = "downloader",
                        required = false,
                        description = "Optional downloader identifier.",
                        type = String.class),
                @ApiParameter(
                        name = "bannedOnly",
                        required = false,
                        description = "Only include banned peers; defaults to false.",
                        type = Boolean.class)
            })
    private void handleGeoIP(Context ctx) {
        IPDB ipdb = iPDBManager.getIpdb();
        if (ipdb == null) {
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.CHARTS_IPDB_NEED_INIT), null));
            return;
        }
        var timeQueryModel = WebUtil.parseTimeQueryModel(ctx);
        var bannedOnly = Boolean.parseBoolean(ctx.queryParam("bannedOnly"));
        var downloader = ctx.queryParam("downloader");
        Map<String, AtomicInteger> ispCounter = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> cnProvinceCounter = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> cnCityCounter = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> countryOrRegionCounter = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> netTypeCounter = new ConcurrentHashMap<>();

        List<String> ips;
        if (bannedOnly) {
            ips = historyService.getDistinctIps(timeQueryModel.startAt(), timeQueryModel.endAt(), downloader);
        } else {
            ips = peerRecordService.getDistinctIps(timeQueryModel.startAt(), timeQueryModel.endAt(), downloader);
        }

        try (ExecutorService service = Executors.newWorkStealingPool()) {
            for (String ip : ips) {
                if (ip == null || ip.isBlank()) {
                    continue;
                }
                service.submit(() -> {
                    try {
                        String determindIp = ip;
                        if (IPAddressUtil.getIPAddress(determindIp).isPrefixed()) {
                            determindIp = IPAddressUtil.getIPAddress(determindIp).toPrefixBlock().getLower().withoutPrefixLength().toCompressedString();
                        }
                        IPGeoData ipGeoData = ipdb.query(InetAddress.getByName(determindIp));
                        String isp = "N/A";
                        if (ipGeoData.getAs() != null) {
                            isp = ipGeoData.getAs().getOrganization();
                        }
                        String countryOrRegion = "N/A";
                        String province = "N/A";
                        String city = "N/A";
                        String netType = "N/A";
                        if (ipGeoData.getCountry() != null) {
                            countryOrRegion = ipGeoData.getCountry().getName();
                        }
                        if (ipGeoData.getCity() != null) {
                            city = ipGeoData.getCity().getName();
                            if (ipGeoData.getCity().getCnProvince() != null) {
                                province = ipGeoData.getCity().getCnProvince();
                            }
                            if (ipGeoData.getCity().getCnCity() != null) {
                                city = ipGeoData.getCity().getCnProvince() + " " + ipGeoData.getCity().getCnCity();
                            }
                        }
                        if (ipGeoData.getNetwork() != null) {
                            isp = ipGeoData.getNetwork().getIsp();
                            netType = ipGeoData.getNetwork().getNetType();
                        }
                        ispCounter.computeIfAbsent(isp, k -> new AtomicInteger()).incrementAndGet();
                        cnProvinceCounter.computeIfAbsent(province, k -> new AtomicInteger()).incrementAndGet();
                        cnCityCounter.computeIfAbsent(city, k -> new AtomicInteger()).incrementAndGet();
                        countryOrRegionCounter.computeIfAbsent(countryOrRegion, k -> new AtomicInteger()).incrementAndGet();
                        netTypeCounter.computeIfAbsent(netType, k -> new AtomicInteger()).incrementAndGet();
                    } catch (UnknownHostException e) {
                        log.error("Unable to resolve the GeoIP data for ip {}", ip, e);
                    }
                });
            }
        }
        ctx.json(new StdResp(true, null, Map.of(
                "isp", ispCounter.entrySet().stream().map((e) -> new SimpleStringIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted((o1, o2) -> Integer.compare(o2.value(), o1.value()))
                        .toList(),
                "province", cnProvinceCounter.entrySet().stream().map((e) -> new SimpleStringIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted((o1, o2) -> Integer.compare(o2.value(), o1.value()))
                        .toList(),
                "region", countryOrRegionCounter.entrySet().stream().map((e) -> new SimpleStringIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted((o1, o2) -> Integer.compare(o2.value(), o1.value()))
                        .toList(),
                "city", cnCityCounter.entrySet().stream().map((e) -> new SimpleStringIntKVDTO(e.getKey(), e.getValue().intValue()))
                        .sorted((o1, o2) -> Integer.compare(o2.value(), o1.value()))
                        .toList()
        )));
    }

    @Override
    public void onDisable() {

    }

    private static final class HandleGeoIPResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "isp",
                    ApiSchemas.array(s.schema(SimpleStringIntKVDTO.class)),
                    "province",
                    ApiSchemas.array(s.schema(SimpleStringIntKVDTO.class)),
                    "region",
                    ApiSchemas.array(s.schema(SimpleStringIntKVDTO.class)),
                    "city",
                    ApiSchemas.array(s.schema(SimpleStringIntKVDTO.class)));
        }
    }

    private static final class HandlePeerTrendsResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "connectedPeersTrend",
                    ApiSchemas.array(s.schema(SimpleOffsetDateTimeIntKVDTO.class)),
                    "bannedPeersTrend",
                    ApiSchemas.array(s.schema(SimpleOffsetDateTimeIntKVDTO.class)));
        }
    }
}
