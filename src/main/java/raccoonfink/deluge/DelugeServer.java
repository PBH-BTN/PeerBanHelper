package raccoonfink.deluge;

import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import raccoonfink.deluge.requests.ConfigRequest;
import raccoonfink.deluge.responses.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

@Slf4j
public final class DelugeServer {
    private final String m_url;
    private final String m_password;
    private final OkHttpClient client;

    private final AtomicInteger m_counter = new AtomicInteger();

    public DelugeServer(final String url, final String password, boolean verifySSL, HTTPUtil httpUtil, String baUser, String baPassword) {
        m_url = url;
        m_password = password;
        this.client = httpUtil
                .disableSSLVerify(httpUtil.newBuilderForDownloader().connectionPool(new ConnectionPool(24, 5, TimeUnit.MINUTES)).authenticator((route, response) -> {
                    if (baUser == null || baPassword == null || HTTPUtil.responseCount(response) > 1) {
                        return null;
                    }
                    String credential = Credentials.basic(baUser, baPassword);
                    return response.request().newBuilder().header("Authorization", credential).build();
                }), !verifySSL).build();
    }

    public DelugeResponse makeRequest(final DelugeRequest delugeRequest) throws DelugeException {
        int connectionResponseCode;
        JsonObject jsonResponse;

        final String postData = delugeRequest.toPostData(m_counter.getAndIncrement());
        // Deluge 2.0 rejects the charset parameter OkHttp adds to string bodies.
        Request.Builder request = new Request.Builder().url(m_url).post(
                RequestBody.create(postData.getBytes(StandardCharsets.UTF_8), MediaType.get("application/json")));
        try (Response resp = client.newCall(request.build()).execute()) {
            connectionResponseCode = resp.code();
            if (!resp.isSuccessful()) {
                throw new DelugeException(resp.code() + " - " + resp.body().string());
            }
            jsonResponse = JsonParser.parseString(resp.body().string()).getAsJsonObject();
        } catch (final IOException e) {
            throw new DelugeException(e);
        }

        if (jsonResponse.has("error") && !jsonResponse.get("error").isJsonNull()) {
            final JsonObject error = jsonResponse.getAsJsonObject("error");
            final String message = error.has("message") ? error.get("message").getAsString() : null;
            final int code = error.has("code") ? error.get("code").getAsInt() : -1;
            final StringBuilder builder = new StringBuilder("Error");
            if (code >= 0) {
                builder.append(" ").append(code);
            }
            if (message != null) {
                builder.append(": ").append(message);
            }
            throw new DelugeException(builder.toString());
        }
        return new DelugeResponse(connectionResponseCode, jsonResponse);
    }

//	private String getCookieHeader() {
//		StringJoiner joiner = new StringJoiner(",");
//		final List<HttpCookie> cookies = m_cookieManager.getCookieStore().getCookies();
//		if (cookies == null) {
//			return "";
//		}
//        for (HttpCookie cookie : cookies) {
//			joiner.add(cookie.toString());
//        }
//		return joiner.toString();
//	}

//	private void addCookies(final List<String> cookies) {
//		if (cookies == null) {
//			return;
//		}
//		for (final String cookie : cookies) {
//			m_cookieManager.getCookieStore().add(null, HttpCookie.parse(cookie).get(0));
//		}
//	}

    public DelugeListMethodsResponse listMethods() throws DelugeException {
        DelugeResponse response = makeRequest(new DelugeRequest("system.listMethods"));
        return new DelugeListMethodsResponse(response.getResponseCode(), response.getResponseData());
    }

    public CheckSessionResponse checkSession() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("auth.check_session"));
        return new CheckSessionResponse(response.getResponseCode(), response.getResponseData());
    }

    public LoginResponse login() throws DelugeException {
        final DelugeRequest request = new DelugeRequest("auth.login", m_password);
        final DelugeResponse response = makeRequest(request);
        return new LoginResponse(response.getResponseCode(), response.getResponseData());
    }

    public DeleteSessionResponse deleteSession() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("auth.delete_session"));
        return new DeleteSessionResponse(response.getResponseCode(), response.getResponseData());
    }

    public void registerEventListeners() throws DelugeException {
        final List<String> events = Arrays.asList("ConfigValueChangedEvent",
                "NewVersionAvailableEvent",
                "PluginDisabledEvent",
                "PluginEnabledEvent",
                "PreTorrentRemovedEvent",
                "SessionPausedEvent",
                "SessionResumedEvent",
                "SessionStartedEvent",
                "TorrentAddedEvent",
                "TorrentFileRenamedEvent",
                "TorrentFinishedEvent",
                "TorrentFolderRenamedEvent",
                "TorrentQueueChangedEvent",
                "TorrentRemovedEvent",
                "TorrentResumedEvent",
                "TorrentStateChangedEvent");

        for (final String event : events) {
            makeRequest(new DelugeRequest("web.register_event_listener", event));
        }
    }

    public ConnectedResponse isConnected() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.connected"));
        return new ConnectedResponse(response.getResponseCode(), response.getResponseData());
    }

    public HostResponse getHosts() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.get_hosts"));
        return new HostResponse(response.getResponseCode(), response.getResponseData(), false);
    }

    public HostResponse getHostStatus(final String id) throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.get_host_status", id));
        return new HostResponse(response.getResponseCode(), response.getResponseData(), true);
    }

    public ConnectedResponse connect(final String id) throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.connect", id));
        if (!response.getResponseData().has("result") || response.getResponseData().get("result").isJsonNull()) {
            return new ConnectedResponse(response.getResponseCode(), response.getResponseData(), true);
        } else {
            return new ConnectedResponse(response.getResponseCode(), response.getResponseData());
        }
    }

    public ConnectedResponse disconnect() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.disconnect"));
        if (!response.getResponseData().has("result") || response.getResponseData().get("result").isJsonNull()) {
            return new ConnectedResponse(response.getResponseCode(), response.getResponseData(), false);
        } else {
            return new ConnectedResponse(response.getResponseCode(), response.getResponseData(), true);
        }
    }

    public EventsResponse getEvents() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("web.get_events"));
        return new EventsResponse(response.getResponseCode(), response.getResponseData());
    }

    public ConfigResponse getConfig() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("core.get_config"));
        return new ConfigResponse(response.getResponseCode(), response.getResponseData());
    }

    public boolean setConfig(ConfigRequest configRequest) throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("core.set_config", configRequest.toRequestJSON()));
        return !determineResponseError(response);
    }

    public PBHActiveTorrentsResponse getActiveTorrents() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("peerbanhelperadapter.get_active_torrents_info"));
        return new PBHActiveTorrentsResponse(response.getResponseCode(), response.getResponseData());
    }

    public PBHActiveTorrentsResponse getAllTorrents() throws DelugeException {
        var response = makeRequest(new DelugeRequest("peerbanhelperadapter.get_torrents_info"));
        return new PBHActiveTorrentsResponse(response.getResponseCode(), response.getResponseData());
    }

    private JsonObject requestObject(String method, Object... params) throws DelugeException {
        var result = makeRequest(new DelugeRequest(method, params)).getResponseData().get("result");
        if (result == null || !result.isJsonObject()) {
            throw new DelugeException("Missing result for " + method);
        }
        return result.getAsJsonObject();
    }

    public int getListenPort() throws DelugeException {
        return requestObject("peerbanhelperadapter.get_network_config").get("listen_port").getAsInt();
    }

    public void setListenPort(int port) throws DelugeException {
        requestObject("peerbanhelperadapter.set_network_config", Map.of("listen_port", port));
    }

    public record TrackerEntry(String url, int tier) {}

    public List<TrackerEntry> getTrackers(String id) throws DelugeException {
        var status = requestObject("core.get_torrent_status", id, List.of("trackers"));
        return status.getAsJsonArray("trackers").asList().stream().map(element -> {
            var entry = element.getAsJsonObject();
            return new TrackerEntry(entry.get("url").getAsString(), entry.get("tier").getAsInt());
        }).toList();
    }

    public void setTrackers(String id, List<TrackerEntry> trackers) throws DelugeException {
        makeRequest(new DelugeRequest("core.set_torrent_trackers", id, trackers));
    }

    public String updateBlocklist(Collection<String> added, Collection<String> removed, String revision) throws DelugeException {
        var result = requestObject("peerbanhelperadapter.update_blocklist", added, removed, revision);
        return result.has("stale") ? null : result.get("revision").getAsString();
    }

    public String replaceBlocklist(Collection<String> addresses) throws DelugeException {
        var result = requestObject("peerbanhelperadapter.replace_blocklist", addresses);
        // Older adapters acknowledge a successful replacement with an empty object.
        return result.has("revision") ? result.get("revision").getAsString() : null;
    }

    public PBHBannedPeersResponse getBannedPeers() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("peerbanhelperadapter.get_blocklist"));
        return new PBHBannedPeersResponse(response.getResponseCode(), response.getResponseData());
    }

    public boolean banPeers(List<String> ips) throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("peerbanhelperadapter.ban_ips", ips));
        return !determineResponseError(response);
    }

    public boolean unbanPeers(List<String> ips) throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("peerbanhelperadapter.unban_ips", ips));
        return !determineResponseError(response);
    }

    public PBHStatisticsResponse queryStatistics() throws DelugeException {
        final DelugeResponse response = makeRequest(new DelugeRequest("peerbanhelperadapter.get_session_totals"));
        return new PBHStatisticsResponse(response.getResponseCode(), response.getResponseData());
    }

    private boolean determineResponseError(DelugeResponse response) {
        if (!response.getResponseData().has("error") || response.getResponseData().get("error").isJsonNull()) {
            return false;
        }
        Object error = response.getResponseData().get("error");
        if (error instanceof Boolean && !(Boolean) error) {
            return false;
        }
        printError(response);
        return true;
    }

    private void printError(DelugeResponse response) {
        JsonObject object = response.getResponseData().getAsJsonObject("error");
        log.info("Error when call Deluge RPC: message={}, code={}", object.get("message").getAsString(), object.get("code").getAsInt());
    }
}

