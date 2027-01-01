package com.ghostchu.peerbanhelper.util.ml;

import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Computes the 26-feature client-local vector strictly aligned with
 * {@code Sparkle3-PeerML/src/sparkle_ml/features.py} (schema_version = 1).
 *
 * <p>Handles downloader-specific quirks observed across PeerBanHelper adapters:
 * placeholder identities ({@code "N/A"}, {@code "Unknown"}, {@code "未知"}),
 * negative traffic/speed values from Transmission ({@code -1}), and nullable {@link PeerFlag}.
 */
public final class PeerFeatureExtractor {

    public static final int SCHEMA_VERSION = 5;

    public static final List<String> FEATURE_NAMES = List.of(
            "torrent_size_log1p",
            "to_peer_mb_log1p",
            "from_peer_mb_log1p",
            "overdownload_ratio",
            "share_ratio",
            "peer_progress",
            "user_progress",
            "is_seeding",
            "user_remaining_progress",
            "peer_progress_advantage",
            "progress_traffic_ratio",
            "zero_progress_download_mb",
            "session_duration_log1p",
            "upload_rate_kbps_log1p",
            "download_rate_kbps_log1p",
            "to_offset_ratio",
            "from_offset_ratio",
            "reconnect_excess_mb_log1p",
            "local_torrents_per_ip",
            "local_ports_per_ip",
            "local_subnet_peers_per_torrent",
            "to_peer_ratio_vs_torrent_median",
            "upload_rate_vs_torrent_median",
            "peer_progress_vs_torrent_median",
            "local_ip_total_share_ratio",
            "local_ip_distinct_identities",
            "local_ip_zero_progress_torrents",
            "peer_port_is_standard",
            "peer_port_is_ephemeral",
            "is_ipv6",
            "is_datacenter_net",
            "downloader_is_qbittorrent",
            "peer_id_len",
            "peer_id_entropy",
            "peer_id_is_azureus_format",
            "peer_id_non_printable_ratio",
            "peer_id_client_match",
            "peer_id_version_matches_client",
            "client_name_len",
            "flags_has_utp",
            "flags_has_encrypted",
            "flags_has_plain_enc",
            "flags_has_incoming",
            "flags_has_interested",
            "flags_has_choked",
            "flags_has_snubbed",
            "flags_has_dht",
            "flags_has_pex",
            "flags_has_lsd",
            "flags_has_unchoked_not_int",
            "geo_country_risk",
            "geo_asn_risk",
            "geo_isp_risk"
    );

    private static final Pattern CLIENT_VER_PATTERN = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");

    public record LocalContext(
            int localSubnetPeersPerTorrent,
            double torrentMedianToBytes,
            double torrentMedianUploadRateKbps,
            double torrentMedianProgress,
            double localIpTotalShareRatio,
            int localIpDistinctIdentities,
            int localIpZeroProgressTorrents
    ) {
        public static LocalContext defaults(double shareRatio, double peerProgress, long toPeerBytes) {
            return defaults(shareRatio, peerProgress, toPeerBytes, 1.0);
        }

        public static LocalContext defaults(double shareRatio, double peerProgress, long toPeerBytes, double uploadRateKbps) {
            return new LocalContext(
                    1,
                    Math.max(1_048_576.0, (double) toPeerBytes),
                    Math.max(1.0, uploadRateKbps),
                    peerProgress,
                    shareRatio,
                    1,
                    (peerProgress <= 0.001 && toPeerBytes >= 16_777_216L) ? 1 : 0
            );
        }
    }

    private static final Set<Integer> STANDARD_BT_PORTS = Set.of(
            6881, 6882, 6883, 6884, 6885, 6886, 6887, 6888, 6889, 51413
    );

    private static final Set<String> PLACEHOLDER_IDENTITIES = Set.of(
            "n/a", "na", "unknown", "未知", "none", "null", "-"
    );

    private static final List<String> DATACENTER_KEYWORDS = List.of(
            "datacenter", "hosting", "idc", "cloud", "机房", "数据中心", "服务器"
    );

    private static final Map<String, List<String>> KNOWN_CLIENT_PREFIXES = Map.ofEntries(
            Map.entry("-qB", List.of("qbittorrent")),
            Map.entry("-TR", List.of("transmission")),
            Map.entry("-DE", List.of("deluge")),
            Map.entry("-UT", List.of("utorrent", "µtorrent", "μtorrent")),
            Map.entry("-UM", List.of("utorrent", "µtorrent", "μtorrent")),
            Map.entry("-UW", List.of("utorrent", "µtorrent", "μtorrent")),
            Map.entry("-UE", List.of("utorrent", "µtorrent", "μtorrent")),
            Map.entry("-BT", List.of("bittorrent")),
            Map.entry("-BC", List.of("bitcomet")),
            Map.entry("-AZ", List.of("vuze", "azureus", "biglybt")),
            Map.entry("-BI", List.of("biglybt")),
            Map.entry("-FD", List.of("freedownloadmanager", "free download manager", "fdm")),
            Map.entry("-AL", List.of("anitorrent")),
            Map.entry("-KT", List.of("ktorrent")),
            Map.entry("-WW", List.of("webtorrent")),
            Map.entry("-WD", List.of("webtorrent")),
            Map.entry("-Lr", List.of("libretorrent")),
            Map.entry("-GT", List.of("anacrolix", "torrent")),
            Map.entry("-tT", List.of("ttorrent")),
            Map.entry("-TIX", List.of("tixati")),
            Map.entry("-GP", List.of("gopeed")),
            Map.entry("-FW", List.of("frostwire")),
            Map.entry("-BL", List.of("bitlord")),
            Map.entry("-XL", List.of("xunlei", "迅雷")),
            Map.entry("-SD", List.of("xunlei", "迅雷")),
            Map.entry("-SP", List.of("bitspirit")),
            Map.entry("-QD", List.of("qqdownload")),
            Map.entry("-XF", List.of("xfplay")),
            Map.entry("-FG", List.of("flashget")),
            Map.entry("-MG", List.of("mediaget")),
            Map.entry("-MO", List.of("monotorrent"))
    );

    private PeerFeatureExtractor() {
    }

    /**
     * Normalize missing or placeholder peer_id / client_name strings (e.g. {@code "N/A"}, {@code "Unknown"})
     * into empty string so training and inference remain strictly consistent.
     */
    public static @NotNull String normalizeIdentity(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (PLACEHOLDER_IDENTITIES.contains(trimmed.toLowerCase(Locale.ROOT))) {
            return "";
        }
        return trimmed;
    }

    public static float @NotNull [] extract(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            long cumulativeToPeerBytes,
            long cumulativeFromPeerBytes,
            long sessionDurationSeconds,
            int localTorrentsPerIp,
            @Nullable IPGeoData geoData,
            double seedingProgressThreshold
    ) {
        return extract(torrent, peer, cumulativeToPeerBytes, cumulativeFromPeerBytes,
                sessionDurationSeconds, localTorrentsPerIp, geoData, seedingProgressThreshold, null);
    }

    public static float @NotNull [] extract(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            long cumulativeToPeerBytes,
            long cumulativeFromPeerBytes,
            long sessionDurationSeconds,
            int localTorrentsPerIp,
            @Nullable IPGeoData geoData,
            double seedingProgressThreshold,
            @Nullable PeerScoringModel.GeoRiskTables geoRiskTables
    ) {
        return extract(torrent, peer, cumulativeToPeerBytes, cumulativeFromPeerBytes,
                sessionDurationSeconds, localTorrentsPerIp, 1, null, geoData, seedingProgressThreshold, geoRiskTables);
    }

    public static float @NotNull [] extract(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            long cumulativeToPeerBytes,
            long cumulativeFromPeerBytes,
            long sessionDurationSeconds,
            int localTorrentsPerIp,
            int localPortsPerIp,
            @Nullable String downloaderType,
            @Nullable IPGeoData geoData,
            double seedingProgressThreshold,
            @Nullable PeerScoringModel.GeoRiskTables geoRiskTables
    ) {
        return extract(
                torrent, peer, cumulativeToPeerBytes, cumulativeFromPeerBytes,
                sessionDurationSeconds, localTorrentsPerIp, localPortsPerIp,
                downloaderType, geoData, seedingProgressThreshold, geoRiskTables, null
        );
    }

    public static float @NotNull [] extract(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            long cumulativeToPeerBytes,
            long cumulativeFromPeerBytes,
            long sessionDurationSeconds,
            int localTorrentsPerIp,
            int localPortsPerIp,
            @Nullable String downloaderType,
            @Nullable IPGeoData geoData,
            double seedingProgressThreshold,
            @Nullable PeerScoringModel.GeoRiskTables geoRiskTables,
            @Nullable LocalContext localContext
    ) {
        double torrentSize = Math.max(0.0, (double) torrent.getSize());
        double toPeer = Math.max(0.0, (double) cumulativeToPeerBytes);
        double fromPeer = Math.max(0.0, (double) cumulativeFromPeerBytes);
        double toOffset = Math.max(0.0, (double) peer.getUploaded());
        double fromOffset = Math.max(0.0, (double) peer.getDownloaded());

        double peerProgress = clamp(peer.getProgress(), 0.0, 1.0);
        double userProgress = clamp(torrent.getProgress(), 0.0, 1.0);
        double durationSec = Math.max(1.0, (double) sessionDurationSeconds);

        double toMb = toPeer / 1_048_576.0;
        double fromMb = fromPeer / 1_048_576.0;

        double overdownloadRatio = clamp(toPeer / Math.max(torrentSize, 1.0), 0.0, 100.0);
        double shareRatio = clamp(fromPeer / (toPeer + 1024.0), 0.0, 100.0);
        double isSeeding = userProgress >= seedingProgressThreshold ? 1.0 : 0.0;
        double userRemainingProgress = clamp(1.0 - userProgress, 0.0, 1.0);
        double peerProgressAdvantage = Math.max(0.0, peerProgress - userProgress);
        double progressTrafficRatio = clamp((peerProgress * torrentSize) / (toPeer + 1_048_576.0), 0.0, 100.0);
        double zeroProgressDlMb = peerProgress <= 0.001 ? Math.log1p(toMb) : 0.0;

        double uploadRateKbps = (toPeer / 1024.0) / durationSec;
        double downloadRateKbps = (fromPeer / 1024.0) / durationSec;
        double toOffsetRatio = clamp(toOffset / (toPeer + 1.0), 0.0, 1.0);
        double fromOffsetRatio = clamp(fromOffset / (fromPeer + 1.0), 0.0, 1.0);
        double reconnectExcessMb = Math.max(0.0, toPeer - toOffset) / 1_048_576.0;
        double localConc = Math.max(1.0, (double) localTorrentsPerIp);
        double localPorts = Math.max(1.0, (double) localPortsPerIp);

        LocalContext ctx = localContext != null
                ? localContext
                : LocalContext.defaults(shareRatio, peerProgress, cumulativeToPeerBytes, uploadRateKbps);
        double localSubnetPeers = Math.max(1.0, (double) ctx.localSubnetPeersPerTorrent());
        double toRatioVsMed = clamp(toPeer / Math.max(ctx.torrentMedianToBytes(), 1_048_576.0), 0.0, 50.0);
        double rateRatioVsMed = clamp(uploadRateKbps / Math.max(ctx.torrentMedianUploadRateKbps(), 1.0), 0.0, 50.0);
        double progVsMed = clamp(peerProgress - ctx.torrentMedianProgress(), -1.0, 1.0);
        double localIpTotalShare = clamp(ctx.localIpTotalShareRatio(), 0.0, 100.0);
        double localIpIdentities = Math.max(1.0, (double) ctx.localIpDistinctIdentities());
        double localIpZeroTorrents = Math.max(0.0, (double) ctx.localIpZeroProgressTorrents());

        int peerPort = peer.getPeerAddress().getPort();
        double portIsStd = STANDARD_BT_PORTS.contains(peerPort) ? 1.0 : 0.0;
        double portIsEphemeral = peerPort >= 49152 ? 1.0 : 0.0;

        String ip = peer.getPeerAddress().getIp();
        double isIpv6 = (ip != null && ip.contains(":")) ? 1.0 : 0.0;

        String netType = (geoData != null && geoData.getNetwork() != null)
                ? geoData.getNetwork().getNetType() : null;
        double isDatacenter = isDatacenterNetType(netType) ? 1.0 : 0.0;
        double downloaderIsQb = (downloaderType != null
                && downloaderType.toLowerCase(Locale.ROOT).contains("qbittorrent")) ? 1.0 : 0.0;

        String peerId = normalizeIdentity(safePeerId(peer));
        String clientName = normalizeIdentity(peer.getClientName());

        double peerIdLen = peerId.length();
        double peerIdEntropy = shannonEntropy(peerId);
        double peerIdAzureus = isAzureusFormat(peerId) ? 1.0 : 0.0;
        double peerIdNonPrint = nonPrintableRatio(peerId);
        double peerIdMatch = peerIdMatchesClient(peerId, clientName);
        double peerIdVerMatch = peerIdVersionMatchesClient(peerId, clientName);
        double clientNameLen = Math.min(clientName.length(), 64);

        PeerFlag flagObj = peer.getFlags();
        String flagsStr = flagObj == null ? "" : (flagObj.getLtStdString() == null ? "" : flagObj.getLtStdString());
        double flagsUtp = flagsStr.indexOf('P') >= 0 ? 1.0 : 0.0;
        double flagsEnc = flagsStr.indexOf('E') >= 0 ? 1.0 : 0.0;
        double flagsPlainEnc = flagsStr.indexOf('e') >= 0 ? 1.0 : 0.0;
        double flagsInc = flagsStr.indexOf('I') >= 0 ? 1.0 : 0.0;
        double flagsInt = (flagsStr.indexOf('d') >= 0 || flagsStr.indexOf('u') >= 0) ? 1.0 : 0.0;
        double flagsChk = (flagsStr.indexOf('D') >= 0 || flagsStr.indexOf('U') >= 0) ? 1.0 : 0.0;
        double flagsSnubbed = flagsStr.indexOf('S') >= 0 ? 1.0 : 0.0;
        double flagsDht = flagsStr.indexOf('H') >= 0 ? 1.0 : 0.0;
        double flagsPex = flagsStr.indexOf('X') >= 0 ? 1.0 : 0.0;
        double flagsLsd = flagsStr.indexOf('L') >= 0 ? 1.0 : 0.0;
        double flagsUnchokedNotInt = (flagsStr.indexOf('K') >= 0 || flagsStr.indexOf('?') >= 0) ? 1.0 : 0.0;

        PeerScoringModel.GeoRiskTables tables = geoRiskTables != null ? geoRiskTables : PeerScoringModel.GeoRiskTables.empty();
        String geoCountry = (geoData != null && geoData.getCountry() != null) ? geoData.getCountry().getIso() : null;
        String geoAsn = (geoData != null && geoData.getAs() != null && geoData.getAs().getNumber() != null)
                ? String.valueOf(geoData.getAs().getNumber()) : null;
        String geoIsp = (geoData != null && geoData.getNetwork() != null) ? geoData.getNetwork().getIsp() : null;
        double geoCountryRisk = tables.countryRisk(geoCountry);
        double geoAsnRisk = tables.asnRisk(geoAsn);
        double geoIspRisk = tables.ispRisk(geoIsp);

        return new float[]{
                (float) Math.log1p(torrentSize),
                (float) Math.log1p(toMb),
                (float) Math.log1p(fromMb),
                (float) overdownloadRatio,
                (float) shareRatio,
                (float) peerProgress,
                (float) userProgress,
                (float) isSeeding,
                (float) userRemainingProgress,
                (float) peerProgressAdvantage,
                (float) progressTrafficRatio,
                (float) zeroProgressDlMb,
                (float) Math.log1p(durationSec),
                (float) Math.log1p(uploadRateKbps),
                (float) Math.log1p(downloadRateKbps),
                (float) toOffsetRatio,
                (float) fromOffsetRatio,
                (float) Math.log1p(reconnectExcessMb),
                (float) Math.log1p(localConc),
                (float) Math.log1p(localPorts),
                (float) Math.log1p(localSubnetPeers),
                (float) toRatioVsMed,
                (float) rateRatioVsMed,
                (float) progVsMed,
                (float) localIpTotalShare,
                (float) Math.log1p(localIpIdentities),
                (float) Math.log1p(localIpZeroTorrents),
                (float) portIsStd,
                (float) portIsEphemeral,
                (float) isIpv6,
                (float) isDatacenter,
                (float) downloaderIsQb,
                (float) peerIdLen,
                (float) peerIdEntropy,
                (float) peerIdAzureus,
                (float) peerIdNonPrint,
                (float) peerIdMatch,
                (float) peerIdVerMatch,
                (float) clientNameLen,
                (float) flagsUtp,
                (float) flagsEnc,
                (float) flagsPlainEnc,
                (float) flagsInc,
                (float) flagsInt,
                (float) flagsChk,
                (float) flagsSnubbed,
                (float) flagsDht,
                (float) flagsPex,
                (float) flagsLsd,
                (float) flagsUnchokedNotInt,
                (float) geoCountryRisk,
                (float) geoAsnRisk,
                (float) geoIspRisk
        };
    }

    public static @NotNull Map<String, Float> toFeatureMap(float @NotNull [] features) {
        if (features.length != FEATURE_NAMES.size()) {
            throw new IllegalArgumentException("Expected " + FEATURE_NAMES.size() + " features, got " + features.length);
        }
        Map<String, Float> map = new LinkedHashMap<>(FEATURE_NAMES.size() * 2);
        for (int i = 0; i < FEATURE_NAMES.size(); i++) {
            map.put(FEATURE_NAMES.get(i), features[i]);
        }
        return map;
    }

    public static @NotNull Map<String, Float> extractAsMap(
            @NotNull Torrent torrent,
            @NotNull Peer peer,
            long cumulativeToPeerBytes,
            long cumulativeFromPeerBytes,
            long sessionDurationSeconds,
            int localTorrentsPerIp,
            int localPortsPerIp,
            @Nullable String downloaderType,
            @Nullable IPGeoData geoData,
            double seedingProgressThreshold,
            @Nullable PeerScoringModel.GeoRiskTables geoRiskTables,
            @Nullable LocalContext localContext
    ) {
        return toFeatureMap(extract(
                torrent, peer, cumulativeToPeerBytes, cumulativeFromPeerBytes,
                sessionDurationSeconds, localTorrentsPerIp, localPortsPerIp,
                downloaderType, geoData, seedingProgressThreshold, geoRiskTables, localContext
        ));
    }

    public static @NotNull String subnetKey(@Nullable String ip) {
        if (ip == null || ip.isBlank()) {
            return "";
        }
        String s = ip.trim();
        int slash = s.indexOf('/');
        if (slash > 0) {
            s = s.substring(0, slash);
        }
        try {
            byte[] raw = InetAddress.getByName(s).getAddress();
            int len = raw.length == 4 ? 3 : Math.min(7, raw.length);
            return HexFormat.of().formatHex(raw, 0, len);
        } catch (Exception ignored) {
            return s;
        }
    }

    private static int parseBase36(char ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'A' && ch <= 'Z') return 10 + (ch - 'A');
        if (ch >= 'a' && ch <= 'z') return 10 + (ch - 'a');
        return -1;
    }

    private static double peerIdVersionMatchesClient(@NotNull String peerId, @NotNull String clientName) {
        if (!isAzureusFormat(peerId) || clientName.isEmpty()) {
            return 0.0;
        }
        Matcher m = CLIENT_VER_PATTERN.matcher(clientName);
        if (!m.find()) {
            return 0.0;
        }
        int major = Integer.parseInt(m.group(1));
        int minor = Integer.parseInt(m.group(2));
        Integer patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : null;
        int d0 = parseBase36(peerId.charAt(3));
        int d1 = parseBase36(peerId.charAt(4));
        int d2 = parseBase36(peerId.charAt(5));
        if (d0 < 0 || d1 < 0 || d2 < 0) {
            return 0.0;
        }
        if (d0 == major && d1 == minor && (patch == null || d2 == patch)) {
            return 1.0;
        }
        return -1.0;
    }

    private static boolean isAzureusFormat(@NotNull String peerId) {
        if (peerId.length() < 8) {
            return false;
        }
        return peerId.charAt(0) == '-'
                && peerId.charAt(7) == '-'
                && Character.isLetter(peerId.charAt(1))
                && Character.isLetter(peerId.charAt(2))
                && Character.isLetterOrDigit(peerId.charAt(3))
                && Character.isLetterOrDigit(peerId.charAt(4))
                && Character.isLetterOrDigit(peerId.charAt(5))
                && Character.isLetterOrDigit(peerId.charAt(6));
    }

    private static double nonPrintableRatio(@NotNull String text) {
        if (text.isEmpty()) {
            return 0.0;
        }
        int nonPrint = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32 || c > 126) {
                nonPrint++;
            }
        }
        return (double) nonPrint / text.length();
    }

    private static @Nullable String safePeerId(@NotNull Peer peer) {
        try {
            return peer.getPeerId();
        } catch (NullPointerException ignored) {
            return null;
        }
    }

    private static boolean isDatacenterNetType(@Nullable String netType) {
        if (netType == null || netType.isBlank()) {
            return false;
        }
        String lower = netType.toLowerCase(Locale.ROOT);
        for (String kw : DATACENTER_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static double shannonEntropy(@NotNull String text) {
        if (text.isEmpty()) {
            return 0.0;
        }
        Map<Character, Integer> counts = new HashMap<>();
        for (int i = 0; i < text.length(); i++) {
            counts.merge(text.charAt(i), 1, Integer::sum);
        }
        double len = text.length();
        double entropy = 0.0;
        for (int count : counts.values()) {
            double p = count / len;
            entropy -= p * (Math.log(p) / Math.log(2.0));
        }
        return entropy;
    }

    private static double peerIdMatchesClient(@NotNull String peerId, @NotNull String clientName) {
        if (peerId.isEmpty() || clientName.isEmpty()) {
            return 0.0;
        }
        String clientLower = clientName.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> entry : KNOWN_CLIENT_PREFIXES.entrySet()) {
            if (peerId.startsWith(entry.getKey())) {
                for (String expected : entry.getValue()) {
                    if (clientLower.contains(expected)) {
                        return 1.0;
                    }
                }
                return -1.0;
            }
        }
        return 0.0;
    }

    private static double clamp(double value, double min, double max) {
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
