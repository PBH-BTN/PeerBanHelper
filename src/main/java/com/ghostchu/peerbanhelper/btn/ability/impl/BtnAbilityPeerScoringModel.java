package com.ghostchu.peerbanhelper.btn.ability.impl;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.btn.BtnNetwork;
import com.ghostchu.peerbanhelper.btn.ability.AbstractBtnAbility;
import com.ghostchu.peerbanhelper.databasent.service.MetadataService;
import com.ghostchu.peerbanhelper.event.btn.BtnPeerScoringModelUpdateEvent;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.URLUtil;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.peerbanhelper.util.ml.PeerScoringModel;
import com.google.gson.JsonObject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
public final class BtnAbilityPeerScoringModel extends AbstractBtnAbility {
    private static final String META_VERSION = "btn.ability.peer_scoring_model.cache.version";
    private static final String META_ETAG = "btn.ability.peer_scoring_model.cache.etag";
    private static final String META_SHA256 = "btn.ability.peer_scoring_model.cache.sha256";
    private static final String META_MODEL_VERSION = "btn.ability.peer_scoring_model.cache.model_version";
    private static final long DEFAULT_INTERVAL_MS = 21_600_000L;
    private static final long DEFAULT_INITIAL_DELAY_MS = 60_000L;

    private final BtnNetwork btnNetwork;
    private final MetadataService metadataDao;
    private final long interval;
    private final String endpoint;
    private final long randomInitialDelay;
    private final boolean powCaptcha;
    private final String configuredSha256;
    private final File cacheFile;
    private final @Nullable OkHttpClient customExternalClient;

    @Getter
    private volatile @Nullable PeerScoringModel activeModel;
    private volatile String cachedVersion = "initial";
    private volatile @Nullable String cachedEtag;

    public BtnAbilityPeerScoringModel(BtnNetwork btnNetwork, MetadataService metadataDao, JsonObject ability) {
        this(
                btnNetwork,
                metadataDao,
                ability,
                new File(Main.getDataDirectory(), "ml/btn-peer-scoring-model.json.gz"),
                null
        );
    }

    public BtnAbilityPeerScoringModel(
            BtnNetwork btnNetwork,
            MetadataService metadataDao,
            JsonObject ability,
            File cacheFile,
            @Nullable OkHttpClient customExternalClient
    ) {
        this.btnNetwork = btnNetwork;
        this.metadataDao = metadataDao;
        this.endpoint = ability.get("endpoint").getAsString();
        this.interval = ability.has("interval") ? ability.get("interval").getAsLong() : DEFAULT_INTERVAL_MS;
        this.randomInitialDelay = ability.has("random_initial_delay")
                ? ability.get("random_initial_delay").getAsLong()
                : DEFAULT_INITIAL_DELAY_MS;
        this.powCaptcha = ability.has("pow_captcha") && ability.get("pow_captcha").getAsBoolean();
        this.configuredSha256 = ability.has("sha256") && !ability.get("sha256").isJsonNull()
                ? ability.get("sha256").getAsString().trim()
                : "";
        this.cacheFile = cacheFile;
        this.customExternalClient = customExternalClient;
        setLastStatus(true, new TranslationComponent(Lang.BTN_STAND_BY));
    }

    @Override
    public String getName() {
        return "BtnAbilityPeerScoringModel";
    }

    @Override
    public TranslationComponent getDisplayName() {
        return new TranslationComponent(Lang.BTN_ABILITY_PEER_SCORING_MODEL_TITLE);
    }

    @Override
    public TranslationComponent getDescription() {
        PeerScoringModel model = activeModel;
        String version = model != null ? model.getVersion() : Objects.requireNonNullElse(cachedVersion, "N/A");
        int trees = model != null ? model.getNumTrees() : 0;
        String sha = model != null ? model.getSha256() : "N/A";
        return new TranslationComponent(Lang.BTN_ABILITY_PEER_SCORING_MODEL_DESCRIPTION, version, trees, sha);
    }

    @Override
    public void load() {
        try {
            loadCacheFile();
            if (activeModel != null) {
                setLastStatus(true, new TranslationComponent(
                        Lang.BTN_ABILITY_PEER_SCORING_MODEL_LOADED_FROM_CACHE,
                        activeModel.getVersion(),
                        activeModel.getNumTrees()
                ));
            }
        } catch (Exception e) {
            log.error(safeTlUI(Lang.BTN_ABILITY_PEER_SCORING_MODEL_LOAD_FAILED_FROM_CACHE), e);
            setLastStatus(false, new TranslationComponent(e.getClass().getName() + ": " + e.getMessage()));
        }
        long initialDelay = randomInitialDelay > 0 ? ThreadLocalRandom.current().nextLong(randomInitialDelay) : 0L;
        getScheduler().scheduleWithFixedDelay(this::updateModel, initialDelay, Math.max(1_000L, interval), TimeUnit.MILLISECONDS);
    }

    public void loadCacheFile() throws IOException {
        String storedVersion = metadataDao.get(META_VERSION);
        String storedEtag = metadataDao.get(META_ETAG);
        if (storedVersion != null && !storedVersion.isBlank()) {
            this.cachedVersion = storedVersion;
        }
        if (storedEtag != null && !storedEtag.isBlank()) {
            this.cachedEtag = storedEtag;
        }
        if (!cacheFile.exists() || !cacheFile.isFile()) {
            return;
        }
        String expected = !configuredSha256.isBlank() ? configuredSha256 : null;
        PeerScoringModel loaded = PeerScoringModel.loadFromFile(cacheFile, expected);
        this.activeModel = loaded;
        if (this.cachedVersion == null || this.cachedVersion.isBlank() || "initial".equals(this.cachedVersion)) {
            this.cachedVersion = loaded.getSha256();
        }
        postUpdateEvent(loaded, this.cachedVersion);
        log.debug("[BTN PeerScoringML] Loaded model {} ({} trees) from cache {}",
                loaded.getVersion(), loaded.getNumTrees(), cacheFile.getAbsolutePath());
    }

    private void updateModel() {
        btnNetwork.getBackgroundTaskManager().addTaskAsync(new FunctionalBackgroundTask(
                new TranslationComponent(Lang.BTN_ABILITY_PEER_SCORING_MODEL_SYNC_SERVER),
                (task, callback) -> updateModelBlocking()
        )).join();
    }

    public void updateModelBlocking() {
        boolean sameOrigin = isSameOrigin(endpoint, btnNetwork.getConfigUrl());
        String version = (cachedVersion == null || cachedVersion.isBlank()) ? "initial" : cachedVersion;
        String requestUrl = sameOrigin ? URLUtil.appendUrl(endpoint, Map.of("rev", version)) : endpoint;

        Request.Builder requestBuilder = new Request.Builder()
                .url(requestUrl)
                .get();
        if (cachedEtag != null && !cachedEtag.isBlank()) {
            requestBuilder.header("If-None-Match", cachedEtag);
        }
        OkHttpClient client;
        if (sameOrigin) {
            client = btnNetwork.getHttpClient();
            if (powCaptcha) {
                btnNetwork.gatherAndSolveCaptchaBlocking(requestBuilder, "peer_scoring_model");
            }
        } else {
            client = getExternalClient();
            requestBuilder.header("User-Agent", safeUserAgent());
        }

        try (Response response = client.newCall(requestBuilder.build()).execute()) {
            if (response.code() == 204 || response.code() == 304) {
                String currentVer = activeModel != null ? activeModel.getVersion() : version;
                setLastStatus(true, new TranslationComponent(
                        Lang.BTN_ABILITY_PEER_SCORING_MODEL_LOADED_FROM_REMOTE_NO_CHANGES,
                        currentVer
                ));
                return;
            }
            if (!response.isSuccessful()) {
                String errBody = response.body() != null ? response.body().string() : "";
                if (errBody.length() > 512) {
                    errBody = errBody.substring(0, 512);
                }
                log.error(safeTlUI(Lang.BTN_REQUEST_FAILS, response.code() + " - " + errBody));
                setLastStatus(false, new TranslationComponent(Lang.BTN_HTTP_ERROR, response.code(), errBody));
                return;
            }

            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty response body");
            }
            byte[] modelBytes = readBounded(body.byteStream(), PeerScoringModel.MAX_MODEL_BYTES);

            String headerSha = response.header("X-BTN-Model-SHA256");
            String effectiveSha = !configuredSha256.isBlank()
                    ? configuredSha256
                    : (headerSha != null && !headerSha.isBlank() ? headerSha.trim() : null);

            PeerScoringModel parsed = PeerScoringModel.loadFromBytes(modelBytes, effectiveSha);
            writeAtomically(cacheFile.toPath(), modelBytes);

            String responseEtag = response.header("ETag");
            String responseVersion = response.header("X-BTN-ContentVersion");
            String newVersion = firstNonBlank(responseVersion, stripQuotes(responseEtag), parsed.getSha256());

            this.activeModel = parsed;
            this.cachedVersion = newVersion;
            if (responseEtag != null && !responseEtag.isBlank()) {
                this.cachedEtag = responseEtag;
                metadataDao.set(META_ETAG, responseEtag);
            }
            metadataDao.set(META_VERSION, newVersion);
            metadataDao.set(META_SHA256, parsed.getSha256());
            metadataDao.set(META_MODEL_VERSION, parsed.getVersion());

            if (btnNetwork.getModuleMatchCache() != null) {
                btnNetwork.getModuleMatchCache().invalidateAll();
            }
            postUpdateEvent(parsed, newVersion);

            log.info(safeTlUI(Lang.BTN_ABILITY_PEER_SCORING_MODEL_LOADED_FROM_REMOTE, parsed.getVersion(), parsed.getNumTrees()));
            setLastStatus(true, new TranslationComponent(
                    Lang.BTN_ABILITY_PEER_SCORING_MODEL_LOADED_FROM_REMOTE,
                    parsed.getVersion(),
                    parsed.getNumTrees()
            ));
        } catch (Exception e) {
            log.error(safeTlUI(Lang.BTN_REQUEST_FAILS, e.getMessage()), e);
            setLastStatus(false, new TranslationComponent(Lang.BTN_UNKNOWN_ERROR, e.getClass().getName() + ": " + e.getMessage()));
        }
    }

    private OkHttpClient getExternalClient() {
        if (customExternalClient != null) {
            return customExternalClient;
        }
        return btnNetwork.getHttpUtil().newBuilder()
                .callTimeout(Duration.ofMinutes(2))
                .build();
    }

    static boolean isSameOrigin(@Nullable String targetUrl, @Nullable String baseConfigUrl) {
        if (targetUrl == null || baseConfigUrl == null || targetUrl.isBlank() || baseConfigUrl.isBlank()) {
            return false;
        }
        try {
            URI target = URI.create(targetUrl.trim());
            URI base = URI.create(baseConfigUrl.trim());
            if (target.getScheme() == null || base.getScheme() == null
                    || target.getHost() == null || base.getHost() == null) {
                return false;
            }
            if (!target.getScheme().equalsIgnoreCase(base.getScheme())) {
                return false;
            }
            if (!target.getHost().equalsIgnoreCase(base.getHost())) {
                return false;
            }
            return effectivePort(target) == effectivePort(base);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Downloaded model exceeds maximum allowed size of " + maxBytes + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, "btn-peerml-", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private static String firstNonBlank(@Nullable String a, @Nullable String b, String fallback) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return fallback;
    }

    private static @Nullable String stripQuotes(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")) {
            trimmed = trimmed.substring(2).trim();
        }
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void postUpdateEvent(PeerScoringModel model, @Nullable String version) {
        try {
            if (Main.getEventBus() != null) {
                Main.getEventBus().post(new BtnPeerScoringModelUpdateEvent(model, version));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safeUserAgent() {
        try {
            String ua = Main.getUserAgent();
            return ua != null && !ua.isBlank() ? ua : "PeerBanHelper";
        } catch (Throwable ignored) {
            return "PeerBanHelper";
        }
    }

    private static String safeTlUI(Lang key, Object... args) {
        try {
            return tlUI(key, args);
        } catch (Throwable ignored) {
            return key.name() + " " + java.util.Arrays.toString(args);
        }
    }
}
