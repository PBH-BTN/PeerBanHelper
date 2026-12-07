package com.ghostchu.peerbanhelper.module.impl.webapi;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

import com.ghostchu.peerbanhelper.DownloaderServer;
import com.ghostchu.peerbanhelper.DownloaderServerImpl.BanDetail;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderLastStatus;
import com.ghostchu.peerbanhelper.downloader.DownloaderManagerImpl;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResults;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.DownloaderStatusDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.DownloaderWrapperDTO;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PopulatedPeerDTO;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.DownloaderDiscovery;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.dns.DNSLookup;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiError;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.DownloaderCreateBody;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.TorrentWrapper;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.sentry.Sentry;

import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.*;

@Slf4j
@Component
public final class PBHDownloaderController extends AbstractFeatureModule {
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private Laboratory laboratory;
    @Autowired
    private DNSLookup dnsLookup;
    @Autowired
    private DownloaderManagerImpl downloaderManager;
    @Autowired
    private DownloaderServer downloaderServer;
    @Autowired
    private DownloaderDiscovery downloaderDiscovery;
    @Autowired
    private IPDBManager iPDBManager;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Downloader API";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-downloader";
    }

    @Override
    public void onEnable() {
        webContainer
                .documentedRoutes()
                .get("/api/downloaders", this::handleDownloaderList, Role.USER_READ)
                .post("/api/downloaders/scan", this::handleDownloaderScan, Role.USER_WRITE);
        webContainer
                .documentedRoutes()
                .put("/api/downloaders", this::handleDownloaderPut, Role.USER_WRITE);
        webContainer
                .documentedRoutes()
                .patch(
                        "/api/downloaders/{downloaderId}",
                        this::handleDownloaderPatch,
                        Role.USER_WRITE)
                .post("/api/downloaders/test", this::handleDownloaderTest, Role.USER_WRITE)
                .delete(
                        "/api/downloaders/{downloaderId}",
                        this::handleDownloaderDelete,
                        Role.USER_WRITE);
        webContainer
                .documentedRoutes()
                .get(
                        "/api/downloaders/{downloaderId}/status",
                        this::handleDownloaderStatus,
                        Role.USER_READ);
        webContainer
                .documentedRoutes()
                .get(
                        "/api/downloaders/{downloaderId}/torrents",
                        this::handleDownloaderTorrents,
                        Role.USER_READ);
        webContainer
                .documentedRoutes()
                .get(
                        "/api/downloaders/{downloaderId}/torrent/{torrentId}/peers",
                        this::handlePeersInTorrentOnDownloader,
                        Role.USER_READ);
    }

    @ApiOperation(
            summary = "Discover local downloaders not already configured",
            response = DownloaderDiscovery.DiscoveredDownloader.class,
            container = ApiOperation.Container.LIST,
            tag = "Downloaders")
    private void handleDownloaderScan(@NotNull Context ctx) {
        List<Integer> addedLocalDownloaderPorts = downloaderManager.getDownloaders().stream()
                .map(downloader -> {
                    var endpoint = downloader.getEndpoint();
                    URI uri = URI.create(endpoint);
                    int port = uri.getPort();
                    String host = uri.getHost();
                    try {
                        InetAddress addr = InetAddress.getByName(host);
                        // check addr if is localhost
                        if (addr.isLoopbackAddress() || addr.isAnyLocalAddress() || addr.isSiteLocalAddress()) {
                            return port;
                        }
                    } catch (UnknownHostException e) {
                        log.debug("Unknown host when scanning downloader: {}", host, e);
                        return null;
                    }
                    return null;
                }).toList();
        var downloaders = downloaderDiscovery.scan(addedLocalDownloaderPorts).join();
        ctx.json(new StdResp(true, null, downloaders));
    }

    @ApiOperation(
            summary = "Create a downloader",
            status = 201,
            requestSchema = HandleDownloaderPutRequestSchema.class,
            tag = "Downloaders",
            errors = {
                @ApiError(
                        status = 400,
                        description =
                                "Unsupported downloader type, invalid configuration, or duplicate"
                                    + " downloader ID or name",
                        payload = String.class),
                @ApiError(status = 500, description = "Failed to create or save the downloader")
            })
    private void handleDownloaderPut(Context ctx) {
        JsonObject draftDownloader = JsonParser.parseString(ctx.body()).getAsJsonObject();
        String id = draftDownloader.get("id").getAsString();
        JsonObject config = draftDownloader.get("config").getAsJsonObject();
        Downloader downloader = downloaderManager.createDownloader(id, config);
        if (downloader == null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_ADD_FAILURE), null));
            return;
        }
        if (downloaderManager.registerDownloader(downloader)) {
            ctx.status(HttpStatus.CREATED);
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.DOWNLOADER_API_CREATED), null));
        } else {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_CREATION_FAILED_ALREADY_EXISTS), null));
            return;
        }
        try {
            downloaderManager.saveDownloaders();
        } catch (IOException e) {
            log.error("Internal server error, unable to create downloader due an I/O exception", e);
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            Sentry.captureException(e);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_CREATION_FAILED_IO_EXCEPTION), null));
        }
    }

    @ApiOperation(
            summary = "Replace and persist downloader configuration",
            tag = "Downloaders",
            requestSchema = HandleDownloaderPatchRequestSchema.class,
            description =
                    "Uses the URL identifier and replaces the downloader instance. Supply a"
                        + " complete config, not a partial merge.",
            errors = {
                @ApiError(
                        status = 400,
                        description = "Invalid configuration or duplicate downloader.",
                        payload = Void.class)
            })
    private void handleDownloaderPatch(Context ctx) {
        String downloaderId = ctx.pathParam("downloaderId");
        JsonObject draftDownloader = JsonParser.parseString(ctx.body()).getAsJsonObject();
        JsonObject config = draftDownloader.get("config").getAsJsonObject();
        Downloader downloader = downloaderManager.createDownloader(downloaderId, config);
        if (downloader == null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_UPDATE_FAILURE), null));
            return;
        }
        // 可能重命名了？
        downloaderManager.stream()
                .filter(d -> d.getId().equals(downloaderId))
                .forEach(d -> downloaderManager.unregisterDownloader(d));
        if (downloaderManager.registerDownloader(downloader)) {
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.DOWNLOADER_API_UPDATED), null));
        } else {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_UPDATE_FAILURE_ALREADY_EXISTS), null));
        }
        try {
            downloaderManager.saveDownloaders();
        } catch (IOException e) {
            log.error("Internal server error, unable to update downloader due an I/O exception", e);
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            Sentry.captureException(e);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_CREATION_FAILED_IO_EXCEPTION), null));
        }
    }

    @ApiOperation(
            summary = "Test downloader login without saving",
            tag = "Downloaders",
            requestSchema = HandleDownloaderPutRequestSchema.class,
            description =
                    "Paused downloaders bypass login. Failed login may return HTTP 200 with"
                        + " success=false.",
            errors = {
                @ApiError(
                        status = 400,
                        description = "Unsupported downloader configuration.",
                        payload = Void.class)
            })
    private void handleDownloaderTest(Context ctx) {
        JsonObject draftDownloader = JsonParser.parseString(ctx.body()).getAsJsonObject();
        JsonObject config = draftDownloader.get("config").getAsJsonObject();
//        if (getServer().getDownloaders().stream().anyMatch(d -> d.getName().equals(name))) {
//            ctx.status(HttpStatus.CONFLICT);
//            ctx.json(Map.of("message", Lang.DOWNLOADER_API_TEST_NAME_EXISTS));
//            return;
//        }
        String id = draftDownloader.get("id").getAsString();
        Downloader downloader = downloaderManager.createDownloader(id, config);
        if (downloader == null) {
            ctx.status(HttpStatus.BAD_REQUEST);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_ADD_FAILURE), null));
            return;
        }
        try {
            if (!downloader.isPaused()) {
                var testResult = downloader.login();
                if (testResult.success()) {
                    ctx.json(new StdResp(true, tl(locale(ctx), Lang.DOWNLOADER_API_TEST_OK), null));
                } else {
                    ctx.json(new StdResp(false, tl(locale(ctx), testResult.message()), null));
                }
                downloader.close();
            } else {
                ctx.json(new StdResp(true, tl(locale(ctx), Lang.DOWNLOADER_API_TEST_BYPASS_PAUSED), null));
            }
        } catch (Exception e) {
            log.error("Validate downloader failed", e);
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            Sentry.captureException(e);
            ctx.json(new StdResp(false, e.getMessage(), null));
        }
    }

    @ApiOperation(
            summary = "Remove a downloader and persist the change",
            tag = "Downloaders",
            errors = {
                @ApiError(status = 404, description = "Downloader not found.", payload = Void.class)
            })
    private void handleDownloaderDelete(Context ctx) {
        String downloaderId = ctx.pathParam("downloaderId");
        Optional<Downloader> selected = downloaderManager.stream().filter(d -> d.getId().equals(downloaderId)).findFirst();
        if (selected.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_REMOVE_NOT_EXISTS), null));
            return;
        }
        Downloader downloader = selected.get();
        downloaderManager.unregisterDownloader(downloader);
        try {
            downloaderManager.saveDownloaders();
            ctx.json(new StdResp(true, tl(locale(ctx), Lang.DOWNLOADER_API_REMOVE_SAVED), null));
        } catch (IOException e) {
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            Sentry.captureException(e);
            ctx.json(new StdResp(false, e.getClass().getName() + ": " + e.getMessage(), null));
        }

    }

    @ApiOperation(
            summary = "List active peers and their rule check results for a torrent",
            response = PopulatedPeerDTO[].class,
            tag = "Downloaders",
            errors = {@ApiError(status = 404, description = "Unknown downloader ID")})
    private void handlePeersInTorrentOnDownloader(Context ctx) {
        String downloaderId = ctx.pathParam("downloaderId");
        String torrentId = ctx.pathParam("torrentId");
        Optional<Downloader> selected = downloaderManager.stream().filter(d -> d.getId().equals(downloaderId)).findFirst();
        if (selected.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_DOWNLOADER_NOT_EXISTS), null));
            return;
        }
        boolean ptr = Main.getMainConfig().getBoolean("lookup.dns-reverse-lookup");

        String locale = locale(ctx);
        List<PopulatedPeerDTO> peerWrappers = new ArrayList<>();
        for (BanDetail detail : getLivePeerDetails(downloaderId)) {
            if (torrentId.equals(detail.torrent().getId())) {
                peerWrappers.add(populatePeerDTO(new PeerWrapper(detail.peer()), ptr, detail.results(), locale));
            }
        }
        ctx.json(new StdResp(true, null, peerWrappers));
    }

    private PopulatedPeerDTO populatePeerDTO(PeerWrapper p, boolean resolvePTR, CheckResults checkResults, String locale) {
        PopulatedPeerDTO dto = new PopulatedPeerDTO(p, null, null,
                checkResults.stream().map(result -> new PopulatedPeerDTO.CheckResultDTO(result, locale)).toList());
        IPDBManager.IPDBResponse response = iPDBManager.queryIPDB(p.getAddress().getAddress().toInetAddress());
        IPGeoData geoData = response.geoData().get();
        if (geoData != null) {
            dto.setGeo(geoData);
        }
        if (dto.getPtrRecord() == null && resolvePTR) {
            //if (laboratory.isExperimentActivated(Experiments.DNSJAVA.getExperiment())) {
            dto.setPtrRecord(dnsLookup.ptr(IPAddressUtil.getIPAddress(p.getAddress().getIp()).toReverseDNSLookupString()).join().orElse(null));
//            } else {
//                try {
//                    dto.setPtrRecord(InetAddress.getByName(p.getPeer().getAddress().getIp()).getCanonicalHostName());
//                } catch (UnknownHostException e) {
//                    dto.setPtrRecord(null);
//                }
//            }
        }

        return dto;
    }

    @ApiOperation(
            summary = "List torrents in the live peer snapshot",
            response = TorrentWrapper.class,
            container = ApiOperation.Container.LIST,
            tag = "Downloaders",
            description =
                    "Only torrents represented in the live peer snapshot appear. Sorted by upload"
                        + " speed then download speed, descending.",
            errors = {
                @ApiError(status = 404, description = "Downloader not found.", payload = Void.class)
            })
    private void handleDownloaderTorrents(@NotNull Context ctx) {
        String downloaderId = ctx.pathParam("downloaderId");
        Optional<Downloader> selected = downloaderManager.stream()
                .filter(d -> d.getId().equals(downloaderId))
                .findFirst();
        if (selected.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_DOWNLOADER_NOT_EXISTS), null));
            return;
        }
        List<TorrentWrapper> torrentWrappers = getLivePeerDetails(downloaderId).stream()
                .map(detail -> new TorrentWrapper(detail.torrent()))
                .distinct()
                .sorted((o1, o2) -> {
                    var compare = Long.compare(o2.getRtUploadSpeed(), o1.getRtUploadSpeed());
                    if (compare != 0) {
                        return compare;
                    } else {
                        return Long.compare(o2.getRtDownloadSpeed(), o1.getRtDownloadSpeed());
                    }
                })
                .toList();
        ctx.json(new StdResp(true, null, torrentWrappers));
    }

    @ApiOperation(
            summary = "Get downloader status",
            response = DownloaderStatusDTO.class,
            tag = "Downloaders",
            errors = {@ApiError(status = 404, description = "Unknown downloader ID")})
    private void handleDownloaderStatus(@NotNull Context ctx) {
        String downloaderId = ctx.pathParam("downloaderId");
        String locale = locale(ctx);
        Optional<Downloader> selected = downloaderManager.stream()
                .filter(d -> d.getId().equals(downloaderId))
                .findFirst();
        if (selected.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(new StdResp(false, tl(locale(ctx), Lang.DOWNLOADER_API_DOWNLOADER_NOT_EXISTS), null));
            return;
        }
        Downloader downloader = selected.get();
        DownloaderLastStatus lastStatus = downloader.getLastStatus();
        var details = getLivePeerDetails(downloaderId);
        long activeTorrents = details.stream()
                .map(detail -> detail.torrent().getHash())
                .distinct().count();
        long activePeers = details.size();

        JsonObject config = downloader.saveDownloaderJson();
        if (ExternalSwitch.parseBoolean("pbh.demoMode")) {
            config.addProperty("endpoint", "REDACTED_IN_DEMO_MODE");
            config.addProperty("username", "REDACTED_IN_DEMO_MODE");
            config.addProperty("password", "REDACTED_IN_DEMO_MODE");
            var bAuth = config.getAsJsonObject("basicAuth");
            if (bAuth != null) {
                bAuth.addProperty("user", "REDACTED_IN_DEMO_MODE");
                bAuth.addProperty("pass", "REDACTED_IN_DEMO_MODE");
                config.add("basicAuth", bAuth);
            }
        }
        ctx.json(new StdResp(true, null, new DownloaderStatusDTO(lastStatus, tl(locale, downloader.getLastStatusMessage() == null ? new TranslationComponent(Lang.STATUS_TEXT_UNKNOWN) : downloader.getLastStatusMessage()), activeTorrents, activePeers, config, downloader.isPaused())));
    }

    private List<BanDetail> getLivePeerDetails(String downloaderId) {
        for (var entry : downloaderServer.getLivePeersSnapshot().entrySet()) {
            if (downloaderId.equals(entry.getKey().getId())) {
                return entry.getValue();
            }
        }
        return List.of();
    }

    @ApiOperation(
            summary = "List configured downloaders",
            response = DownloaderWrapperDTO.class,
            container = ApiOperation.Container.LIST,
            tag = "Downloaders")
    private void handleDownloaderList(@NotNull Context ctx) {
        List<DownloaderWrapperDTO> downloaders = downloaderManager
                .stream().map(d -> new DownloaderWrapperDTO(d.getId(), d.getName(), ExternalSwitch.parseBoolean("pbh.demoMode") ? "REDACTED_IN_DEMO_MODE" : d.getEndpoint(), d.getType().toLowerCase(), d.isPaused()))
                .toList();
        ctx.json(new StdResp(true, null, downloaders));
    }


    @Override
    public void onDisable() {

    }

    record DraftDownloader(String id, String name, JsonObject config) {
    }


    private static final class HandleDownloaderPutRequestSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator schemas) {
            return DownloaderCreateBody.schema(schemas);
        }
    }

    private static final class HandleDownloaderPatchRequestSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            var schema = DownloaderCreateBody.schema(s);
            schema.getAsJsonObject("properties").remove("id");
            schema.getAsJsonArray("required").remove(0);
            return schema;
        }
    }
}
