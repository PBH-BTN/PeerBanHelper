package com.ghostchu.peerbanhelper.module.impl.webapi;

import com.ghostchu.peerbanhelper.web.openapi.ApiDoc;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.google.gson.JsonObject;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.ghostchu.peerbanhelper.btn.BtnNetwork;
import com.ghostchu.peerbanhelper.btn.ability.impl.BtnAbilityIpQuery;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTimeSeen;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTotalTraffic;
import com.ghostchu.peerbanhelper.databasent.service.HistoryService;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.table.HistoryEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import com.ghostchu.peerbanhelper.downloader.DownloaderManagerImpl;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.monitor.ActiveMonitoringModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.AccessHistoryDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.BanHistoryDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PeerInfoDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.TorrentEntityDTO;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.URLUtil;
import com.ghostchu.peerbanhelper.util.dns.DNSLookup;
import com.ghostchu.peerbanhelper.util.ipdb.IPDB;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.util.query.Orderable;
import com.ghostchu.peerbanhelper.util.query.PBHPage;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.common.net.HostAndPort;
import com.google.gson.JsonParseException;
import inet.ipaddr.IPAddressString;
import okhttp3.HttpUrl;
import io.javalin.http.Context;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

@Component
@Slf4j
public final class PBHPeerController extends AbstractFeatureModule {
    private static final int MAX_QUERY_LENGTH = 128;
    private static final int MAX_COMMENT_JSON_LENGTH = 64 * 1024;
    private final JavalinWebContainer javalinWebContainer;
    private final HistoryService historyDao;
    private final PeerRecordService peerRecordDao;
    private final DNSLookup dnsLookup;
    private final DownloaderManagerImpl downloaderManager;
    private final TorrentService torrentDao;
    private final IPDBManager iPDBManager;
    private final BtnNetwork btnNetwork;

    public PBHPeerController(JavalinWebContainer javalinWebContainer,
                             HistoryService historyDao, PeerRecordService peerRecordDao,
                             ActiveMonitoringModule activeMonitoringModule,
                             Laboratory laboratory, DNSLookup dnsLookup, DownloaderManagerImpl downloaderManager,
                             TorrentService torrentDao, IPDBManager iPDBManager,
                             @Autowired(required = false) BtnNetwork btnNetwork) {
        super();
        this.javalinWebContainer = javalinWebContainer;
        this.historyDao = historyDao;
        this.peerRecordDao = peerRecordDao;
        this.dnsLookup = dnsLookup;
        this.downloaderManager = downloaderManager;
        this.torrentDao = torrentDao;
        this.iPDBManager = iPDBManager;
        this.btnNetwork = btnNetwork; // TODO: 测试禁用的情况下的依赖注入
    }

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "Peer Controller";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-controller";
    }

    @Override
    public void onEnable() {
        javalinWebContainer
                .documentedRoutes()
                .get(
                        "/api/peer/btnLookup",
                        this::handleBtnLookup,
                        Role.USER_READ,
                        ApiDoc.json("Look up an IP or CIDR through BTN", JsonObject.class)
                                .tag("BTN")
                                .query(
                                        "query",
                                        true,
                                        "IP address or CIDR; nonblank, at most 128 characters.",
                                        String.class)
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class))
                                .description(
                                        "The data object is supplied by the negotiated BTN service;"
                                            + " its fields may evolve independently."))
                .get(
                        "/api/peer/btnComments",
                        this::handleBtnComments,
                        Role.USER_READ,
                        ApiDoc.json("List BTN comments for a scope", JsonObject.class)
                                .tag("BTN")
                                .query(
                                        "scope",
                                        true,
                                        "IP address or CIDR scope; nonblank, at most 128"
                                            + " characters.",
                                        String.class)
                                .query(
                                        "page",
                                        false,
                                        "Page number; defaults to 1 and is clamped to at least 1.",
                                        Integer.class)
                                .query(
                                        "pageSize",
                                        false,
                                        "Defaults to 5; upstream size is clamped to 1..50.",
                                        Integer.class)
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class))
                                .description(
                                        "The paginated data object is supplied by BTN and is not a"
                                            + " PBHPage."))
                .post(
                        "/api/peer/btnComments",
                        this::handleBtnCreateComment,
                        Role.USER_WRITE,
                        ApiDoc.json("Create a BTN comment", JsonObject.class)
                                .tag("BTN")
                                .body(BtnAbilityIpQuery.CreateComment.class)
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class)))
                .put(
                        "/api/peer/btnComments/{id}",
                        this::handleBtnUpdateComment,
                        Role.USER_WRITE,
                        ApiDoc.json("Update a BTN comment", JsonObject.class)
                                .tag("BTN")
                                .body(BtnAbilityIpQuery.UpdateComment.class)
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class)))
                .delete(
                        "/api/peer/btnComments/{id}",
                        this::handleBtnDeleteComment,
                        Role.USER_WRITE,
                        ApiDoc.json("Delete a BTN comment", Void.class)
                                .tag("BTN")
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class)))
                .post(
                        "/api/peer/btnCommentCounts",
                        this::handleBtnCommentCounts,
                        Role.USER_READ,
                        ApiDoc.json("Get BTN comment counts for IP addresses", Object.class)
                                .tag("BTN")
                                .body(
                                        s -> {
                                            var schema = ApiSchemas.array(s.schema(String.class));
                                            schema.addProperty("minItems", 1);
                                            schema.addProperty("maxItems", 50);
                                            return schema;
                                        })
                                .payload(
                                        s ->
                                                ApiSchemas.map(
                                                        ApiSchemas.nullable(s.schema(Long.class))))
                                .description(
                                        "Maps each original input address to a count. CIDRs, zone"
                                            + " IDs and address ranges are rejected; equivalent"
                                            + " addresses are deduplicated for the upstream"
                                            + " request.")
                                .errors(
                                        new ApiDoc.ErrorResponse(
                                                400,
                                                "Invalid request or upstream validation failure.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                409, "Upstream revision conflict.", Void.class),
                                        new ApiDoc.ErrorResponse(
                                                422,
                                                "Upstream authorization failure or item not found.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                429,
                                                "Upstream rate limit or a batch request is already"
                                                    + " in progress.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                501,
                                                "BTN ability or endpoint not configured.",
                                                Void.class),
                                        new ApiDoc.ErrorResponse(
                                                502,
                                                "BTN network or upstream server failure.",
                                                Void.class)))
                .get(
                        "/api/peer/info/{ip}",
                        this::handleInfo,
                        Role.USER_READ,
                        ApiDoc.json(
                                        "Read address traffic, history totals and GeoIP"
                                            + " information",
                                        PeerInfoDTO.class)
                                .tag("Peers"))
                .get(
                        "/api/peer/accessHistory/{ip}",
                        this::handleAccessHistory,
                        ApiDoc.paged("Read address accessHistory", AccessHistoryDTO.class)
                                .tag("Peers")
                                .query(ApiDoc.Query.PAGE, ApiDoc.Query.ORDER_BY),
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/peer/banHistory/{ip}",
                        this::handleBanHistory,
                        ApiDoc.paged("Read address banHistory", BanHistoryDTO.class)
                                .tag("Peers")
                                .query(ApiDoc.Query.PAGE, ApiDoc.Query.ORDER_BY),
                        Role.USER_READ,
                        Role.PBH_PLUS)
                .get(
                        "/api/peer/btnQuery/{ip}",
                        this::handleBtnQuery,
                        Role.USER_READ,
                        ApiDoc.json(
                                        "Query BTN address history",
                                        BtnAbilityIpQuery.IpQueryResult.class).nullablePayload()
                                .tag("BTN")
                                .description(
                                        "Returns success=false with null data if BTN or the"
                                            + " IP-query ability is unavailable."))
                .get(
                        "/api/peer/btnQueryIframe/{ip}",
                        this::handleBtnQueryIFrame,
                        Role.USER_READ,
                        ApiDoc.json("Get the BTN address-query iframe URL", String.class).nullablePayload()
                                .tag("BTN")
                                .description(
                                        "The returned URL contains BTN credentials. Returns"
                                            + " success=false with null data when the ability is"
                                            + " unavailable."));
    }

    private void handleBtnQueryIFrame(@NotNull Context ctx) {
        HostAndPort hostAndPort = HostAndPort.fromString(ctx.pathParam("ip"));
        var ipAddress = IPAddressUtil.getIPAddress(hostAndPort.getHost());
        String ip = ipAddress.toCompressedString();
        if (btnNetwork == null) {
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.BTN_NETWORK_NOT_ENABLED), null));
            return;
            /**/
        }
        var ability = btnNetwork.getAbilities().get(BtnAbilityIpQuery.class);
        if (ability == null) {
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.BTN_ABILITY_IP_QUERY_NOT_PROVIDED), null));
            return;
        }
        BtnAbilityIpQuery queryAbility = (BtnAbilityIpQuery) ability;
        var url = URLUtil.appendUrl(queryAbility.getIframeEndpoint(), Map.of(
                "ip", ip,
                "appId", btnNetwork.getAppId(),
                "appSecret", btnNetwork.getAppSecret(),
                "hardwareId", btnNetwork.getBtnHardwareId(),
                "installationId", btnNetwork.getInstallationId()
        ));
        ctx.json(new StdResp(true, null, url));
    }

    private void handleBtnQuery(@NotNull Context ctx) throws IOException {
        // 转换 IP 格式到 PBH 统一内部格式
        HostAndPort hostAndPort = HostAndPort.fromString(ctx.pathParam("ip"));
        var ipAddress = IPAddressUtil.getIPAddress(hostAndPort.getHost());
        String ip = ipAddress.toCompressedString();

        if (btnNetwork == null) {
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.BTN_NETWORK_NOT_ENABLED), null));
            return;
        }
        var ability = btnNetwork.getAbilities().get(BtnAbilityIpQuery.class);
        if (ability == null) {
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.BTN_ABILITY_IP_QUERY_NOT_PROVIDED), null));
            return;
        }
        BtnAbilityIpQuery queryAbility = (BtnAbilityIpQuery) ability;
        var query = queryAbility.query(ip);
        ctx.json(new StdResp(true, null, query));
    }

    private void handleBtnLookup(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getLookupEndpoint,
                ability -> ability.lookup(queryParameter(ctx, "query")));
    }

    private void handleBtnComments(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getCommentsEndpoint, ability -> {
            int page = ctx.queryParamAsClass("page", Integer.class).getOrDefault(1);
            int pageSize = ctx.queryParamAsClass("pageSize", Integer.class).getOrDefault(BtnAbilityIpQuery.DEFAULT_COMMENT_PAGE_SIZE);
            return ability.listComments(queryParameter(ctx, "scope"), Math.max(page, 1), pageSize);
        });
    }

    private void handleBtnCreateComment(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getCommentsEndpoint,
                ability -> ability.createComment(readBody(ctx, BtnAbilityIpQuery.CreateComment.class)));
    }

    private void handleBtnUpdateComment(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getCommentsEndpoint,
                ability -> ability.updateComment(commentId(ctx), readBody(ctx, BtnAbilityIpQuery.UpdateComment.class)));
    }

    private void handleBtnDeleteComment(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getCommentsEndpoint, ability -> {
            ability.deleteComment(commentId(ctx));
            return null;
        });
    }

    private void handleBtnCommentCounts(Context ctx) {
        runBtnRequest(ctx, BtnAbilityIpQuery::getCommentCountsEndpoint, ability -> {
            String[] ips = readBody(ctx, String[].class);
            if (ips.length == 0 || ips.length > BtnAbilityIpQuery.MAX_COMMENT_COUNT_BATCH) {
                throw new IllegalArgumentException("Expected between 1 and 50 IP addresses");
            }
            Map<String, String> canonical = new LinkedHashMap<>();
            for (String ip : ips) {
                canonical.put(ip, canonicalHost(ip));
            }
            List<String> addresses = canonical.values().stream().distinct().toList();
            Map<String, Long> counts = ability.queryCommentCounts(addresses);
            Map<String, Long> result = new LinkedHashMap<>();
            canonical.forEach((input, address) -> result.put(input, counts.get(address)));
            return result;
        });
    }

    private void runBtnRequest(Context ctx, Function<BtnAbilityIpQuery, HttpUrl> endpoint, BtnRequest request) {
        var configured = btnNetwork == null ? null : btnNetwork.getAbilities().get(BtnAbilityIpQuery.class);
        if (!(configured instanceof BtnAbilityIpQuery ability) || endpoint.apply(ability) == null) {
            Lang message = btnNetwork == null ? Lang.BTN_NETWORK_NOT_ENABLED : Lang.BTN_ABILITY_IP_QUERY_NOT_PROVIDED;
            ctx.status(501).json(new StdResp(false, tl(locale(ctx), message), null));
            return;
        }
        try {
            ctx.json(new StdResp(true, null, request.execute(ability)));
        } catch (BtnAbilityIpQuery.UpstreamException e) {
            // PBH uses 401/403 to signal a local session failure. Keep upstream failures distinct.
            int status = switch (e.getStatus()) {
                case 400, 409, 429 -> e.getStatus();
                case 401, 403, 404 -> 422;
                default -> 502;
            };
            String message = e.getMessage() == null
                    ? tl(locale(ctx), Lang.BTN_REQUEST_FAILS, e.getStatus())
                    : e.getMessage();
            ctx.status(status).json(new StdResp(false, message, null));
        } catch (IOException e) {
            ctx.status(502).json(new StdResp(false, tl(locale(ctx), Lang.BTN_REQUEST_FAILS, 502), null));
        }
    }

    private static String queryParameter(Context ctx, String key) {
        String value = ctx.queryParam(key);
        if (value == null || value.isBlank() || value.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException("An IP address or CIDR is required");
        }
        return value;
    }

    private static long commentId(Context ctx) {
        long id = ctx.pathParamAsClass("id", Long.class).get();
        if (id <= 0) {
            throw new IllegalArgumentException("Invalid comment ID");
        }
        return id;
    }

    private static <T> T readBody(Context ctx, Class<T> type) {
        if (ctx.body().length() > MAX_COMMENT_JSON_LENGTH) {
            throw new IllegalArgumentException("Request body is too large");
        }
        try {
            T body = ctx.bodyAsClass(type);
            if (body != null) {
                return body;
            }
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("Invalid JSON request body", e);
        }
        throw new IllegalArgumentException("A JSON request body is required");
    }

    private static String canonicalHost(String input) {
        if (input == null || input.length() > MAX_QUERY_LENGTH || input.indexOf('%') >= 0) {
            throw new IllegalArgumentException("Expected an IP address");
        }
        var address = new IPAddressString(input).getAddress();
        if (address == null || address.isMultiple() || address.getNetworkPrefixLength() != null) {
            throw new IllegalArgumentException("Expected an IP address");
        }
        if (address.isIPv4Convertible()) {
            address = address.toIPv4();
        }
        return address.toCompressedString();
    }

    @FunctionalInterface
    private interface BtnRequest {
        Object execute(BtnAbilityIpQuery ability) throws IOException;
    }

    private void handleInfo(Context ctx) {
        // 转换 IP 格式到 PBH 统一内部格式
        HostAndPort hostAndPort = HostAndPort.fromString(ctx.pathParam("ip"));
        var ipAddress = IPAddressUtil.getIPAddress(hostAndPort.getHost());
        InetAddress inet = ipAddress.toInetAddress();
        long banCount = historyDao.countHistoriesByIp(inet);
        long torrentAccessCount = peerRecordDao.countRecordsByIp(inet);

        IPAddressTotalTraffic upDownResult = peerRecordDao.queryAddressTotalTraffic(inet);
        long uploadedToPeer = upDownResult.getTotalUploaded();
        long downloadedFromPeer = upDownResult.getTotalDownloaded();
        IPAddressTimeSeen timeSeen = peerRecordDao.queryAddressTimeSeen(inet);
        OffsetDateTime firstTimeSeen = timeSeen.getFirstTimeSeen();
        OffsetDateTime lastTimeSeen = timeSeen.getLastTimeSeen();
        IPDB ipdb = iPDBManager.getIpdb();
        IPGeoData geoIP = null;
        try {
            if (ipdb != null) {
                geoIP = ipdb.query(ipAddress.toInetAddress());
            }
        } catch (Exception e) {
            log.warn("Unable to perform GeoIP query for ip {}", inet);
        }
        String ptrLookup = null;
        try {
            //if (laboratory.isExperimentActivated(Experiments.DNSJAVA.getExperiment())) {
            ptrLookup = dnsLookup.ptr(inet.getHostAddress()).get(3, TimeUnit.SECONDS).orElse(null);
//            } else {
//                ptrLookup = CompletableFuture.supplyAsync(() -> ipAddress.toInetAddress().getCanonicalHostName()).get(3, TimeUnit.SECONDS);
//            }
        } catch (Exception ignored) {
        }
        boolean btnQueryAvailable = false;
        if (btnNetwork != null) {
            var ability = btnNetwork.getAbilities().get(BtnAbilityIpQuery.class);
            if (ability != null) {
                btnQueryAvailable = true;
            }
        }
        var info = new PeerInfoDTO(
                banCount > 0 || torrentAccessCount > 0,
                inet.getHostAddress(), firstTimeSeen, lastTimeSeen, banCount, torrentAccessCount,
                uploadedToPeer, downloadedFromPeer, geoIP, ptrLookup, btnQueryAvailable);
        ctx.json(new StdResp(true, null, info));
    }


    private void handleBanHistory(Context ctx) {
        InetAddress ip = IPAddressUtil.getIPAddress(ctx.pathParam("ip")).toInetAddress();
        Pageable pageable = new Pageable(ctx);
        Orderable orderBy = new Orderable(Map.of("ban_at", false), ctx)
                .addRemapping("banAt", "ban_at")
                .addRemapping("unbanAt", "unban_at")
                .addRemapping("peerIp", "ip")
                .addRemapping("peerPort", "port")
                .addRemapping("peerId", "peer_id")
                .addRemapping("peerClientName", "peer_client_name")
                .addRemapping("peerUploaded", "peer_uploaded")
                .addRemapping("peerDownloaded", "peer_downloaded")
                .addRemapping("peerProgress", "peer_progress")
                .addRemapping("torrentInfoHash", "torrent_info_hash")
                .addRemapping("module", "module_name")
                .addRemapping("rule", "rule_name")
                .addRemapping("description", "description");
        IPage<HistoryEntity> page = historyDao.queryBanHistoryByIp(pageable.toPage(), ip, orderBy);
        page.convert(entity -> {
            TorrentEntityDTO torrentEntityDTO = TorrentEntityDTO.from(torrentDao.getById(entity.getTorrentId()));
            return new BanHistoryDTO(
                    entity.getBanAt(),
                    entity.getUnbanAt(),
                    entity.getIp().getHostAddress(),
                    entity.getPort(),
                    entity.getPeerId(),
                    entity.getPeerClientName(),
                    entity.getPeerUploaded(),
                    entity.getPeerDownloaded(),
                    entity.getPeerProgress(),
                    torrentEntityDTO.infoHash(),
                    torrentEntityDTO.name(),
                    torrentEntityDTO.size(),
                    entity.getModuleName(),
                    tl(locale(ctx), entity.getRuleName()),
                    tl(locale(ctx), entity.getDescription()),
                    downloaderManager.getDownloadInfo(entity.getDownloader())
            );
        });
        ctx.json(new StdResp(true, null, PBHPage.from(page)));
    }


    private void handleAccessHistory(Context ctx) {
        InetAddress ip = IPAddressUtil.getIPAddress(ctx.pathParam("ip")).toInetAddress();
        Pageable pageable = new Pageable(ctx);
        Orderable orderBy = new Orderable(Map.of("last_time_seen", false, "address", false, "port", true), ctx)
                .addRemapping("peerId", "peer_id")
                .addRemapping("clientName", "client_name")
                .addRemapping("firstTimeSeen", "first_time_seen")
                .addRemapping("lastTimeSeen", "last_time_seen");
        IPage<PeerRecordEntity> page = peerRecordDao.queryAccessHistoryByIp(pageable.toPage(), ip, orderBy);
        IPage<AccessHistoryDTO> accessHistoryDTOIPage = page.convert(entity -> new AccessHistoryDTO(
                entity.getId(),
                entity.getAddress().getHostAddress(),
                entity.getPort(),
                TorrentEntityDTO.from(torrentDao.getById(entity.getTorrentId())),
                downloaderManager.getDownloadInfo(entity.getDownloader()),
                entity.getPeerId(),
                entity.getClientName(),
                entity.getUploaded(),
                entity.getUploadedOffset(),
                entity.getUploadSpeed(),
                entity.getDownloaded(),
                entity.getDownloadedOffset(),
                entity.getDownloadSpeed(),
                entity.getLastFlags(),
                entity.getFirstTimeSeen(),
                entity.getLastTimeSeen()

        ));
        ctx.json(new StdResp(true, null, PBHPage.from(accessHistoryDTOIPage)));
    }


    @Override
    public void onDisable() {

    }

}
