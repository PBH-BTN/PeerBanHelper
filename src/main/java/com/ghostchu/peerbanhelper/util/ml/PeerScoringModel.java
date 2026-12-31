package com.ghostchu.peerbanhelper.util.ml;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.Getter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Pure Java, zero-JNI LightGBM GBDT inference engine for models exported by Sparkle3-PeerML
 * ({@code sparkle3-peerml-gbdt-v1} format).
 */
public final class PeerScoringModel {
    public static final String EXPECTED_FORMAT = "sparkle3-peerml-gbdt-v1";
    public static final int MAX_MODEL_BYTES = 32 * 1024 * 1024;

    @Getter
    private final String version;
    @Getter
    private final int schemaVersion;
    @Getter
    private final List<String> featureNames;
    private final int[] extractorIndexMap;
    @Getter
    private final boolean exactExtractorMatch;
    @Getter
    private final int matchedFeatureCount;
    @Getter
    private final List<String> missingFeatures;
    private final int expectedExtractorFeatureCount;
    @Getter
    private final double shadowThreshold;
    @Getter
    private final double enforceThreshold;
    @Getter
    private final double baseScore;
    @Getter
    private final String sha256;
    @Getter
    private final GeoRiskTables geoRiskTables;
    private final TreeNode[] trees;

    public record GeoRiskTables(
            double defaultPrior,
            Map<String, Double> country,
            Map<String, Double> asn,
            Map<String, Double> isp
    ) {
        public static GeoRiskTables empty() {
            return new GeoRiskTables(0.05, Map.of(), Map.of(), Map.of());
        }

        public double countryRisk(@Nullable String countryIso) {
            if (countryIso == null || countryIso.isBlank()) return defaultPrior;
            return country.getOrDefault(countryIso.trim().toUpperCase(Locale.ROOT), defaultPrior);
        }

        public double asnRisk(@Nullable String asnStr) {
            if (asnStr == null || asnStr.isBlank()) return defaultPrior;
            return asn.getOrDefault(asnStr.trim(), defaultPrior);
        }

        public double ispRisk(@Nullable String ispStr) {
            if (ispStr == null || ispStr.isBlank()) return defaultPrior;
            return isp.getOrDefault(ispStr.trim(), defaultPrior);
        }
    }

    private PeerScoringModel(
            String version,
            int schemaVersion,
            List<String> featureNames,
            int[] extractorIndexMap,
            boolean exactExtractorMatch,
            int matchedFeatureCount,
            List<String> missingFeatures,
            int expectedExtractorFeatureCount,
            double shadowThreshold,
            double enforceThreshold,
            double baseScore,
            String sha256,
            GeoRiskTables geoRiskTables,
            TreeNode[] trees
    ) {
        this.version = version;
        this.schemaVersion = schemaVersion;
        this.featureNames = List.copyOf(featureNames);
        this.extractorIndexMap = extractorIndexMap;
        this.exactExtractorMatch = exactExtractorMatch;
        this.matchedFeatureCount = matchedFeatureCount;
        this.missingFeatures = List.copyOf(missingFeatures);
        this.expectedExtractorFeatureCount = expectedExtractorFeatureCount;
        this.shadowThreshold = shadowThreshold;
        this.enforceThreshold = enforceThreshold;
        this.baseScore = baseScore;
        this.sha256 = sha256;
        this.geoRiskTables = geoRiskTables;
        this.trees = trees;
    }

    public int getNumTrees() {
        return trees.length;
    }

    public static @NotNull PeerScoringModel loadFromFile(@NotNull File file, @Nullable String expectedSha256) throws IOException {
        byte[] fileBytes;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            fileBytes = readBoundedBytes(in, MAX_MODEL_BYTES, "Model file");
        }
        return loadFromBytes(fileBytes, expectedSha256);
    }

    public static @NotNull PeerScoringModel loadFromBytes(byte @NotNull [] fileBytes, @Nullable String expectedSha256) throws IOException {
        if (fileBytes.length == 0) {
            throw new IOException("Model payload is empty");
        }
        if (fileBytes.length > MAX_MODEL_BYTES) {
            throw new IOException("Model payload exceeds maximum allowed size of " + MAX_MODEL_BYTES + " bytes");
        }
        String actualSha256 = sha256Hex(fileBytes);
        if (expectedSha256 != null && !expectedSha256.isBlank()
                && !expectedSha256.trim().equalsIgnoreCase(actualSha256)) {
            throw new IOException("Model SHA-256 mismatch: expected=" + expectedSha256.trim() + ", actual=" + actualSha256);
        }
        boolean isGzip = fileBytes.length >= 2
                && (fileBytes[0] == (byte) 0x1f)
                && (fileBytes[1] == (byte) 0x8b);
        byte[] jsonBytes;
        if (isGzip) {
            try (InputStream rawStream = new ByteArrayInputStream(fileBytes);
                 InputStream gzipStream = new GZIPInputStream(rawStream)) {
                jsonBytes = readBoundedBytes(gzipStream, MAX_MODEL_BYTES, "Decompressed model JSON");
            }
        } else {
            jsonBytes = fileBytes;
        }
        try (InputStreamReader reader = new InputStreamReader(new ByteArrayInputStream(jsonBytes), StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) {
                throw new IOException("Model JSON root must be an object");
            }
            return parseJson(parsed.getAsJsonObject(), actualSha256);
        }
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes, String label) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException(label + " exceeds maximum allowed size of " + maxBytes + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    public static @NotNull PeerScoringModel parseJson(@NotNull JsonObject root, @NotNull String sha256) throws IOException {
        String format = root.has("format") ? root.get("format").getAsString() : "";
        if (!EXPECTED_FORMAT.equals(format)) {
            throw new IOException("Unsupported model format: " + format + " (expected " + EXPECTED_FORMAT + ")");
        }
        String version = root.has("version") ? root.get("version").getAsString() : "unknown";
        int schemaVersion = root.has("schema_version") ? root.get("schema_version").getAsInt() : 1;

        List<String> featureNames = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        JsonArray featuresArr = root.getAsJsonArray("feature_names");
        if (featuresArr == null || featuresArr.isEmpty()) {
            throw new IOException("Model JSON missing feature_names");
        }
        for (JsonElement el : featuresArr) {
            if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new IOException("Model feature_names must contain non-empty strings");
            }
            String name = el.getAsString();
            if (name.isBlank()) {
                throw new IOException("Model feature_names contains blank feature name");
            }
            if (!seenNames.add(name)) {
                throw new IOException("Model feature_names contains duplicate feature name: '" + name + "'");
            }
            featureNames.add(name);
        }
        List<String> expectedFeatures = PeerFeatureExtractor.FEATURE_NAMES;
        Map<String, Integer> expectedIndex = new HashMap<>(expectedFeatures.size() * 2);
        for (int i = 0; i < expectedFeatures.size(); i++) {
            expectedIndex.put(expectedFeatures.get(i), i);
        }
        int[] extractorIndexMap = new int[featureNames.size()];
        int matchedFeatureCount = 0;
        List<String> missingFeatures = new ArrayList<>();
        for (int i = 0; i < featureNames.size(); i++) {
            String name = featureNames.get(i);
            Integer idx = expectedIndex.get(name);
            if (idx != null) {
                extractorIndexMap[i] = idx;
                matchedFeatureCount++;
            } else {
                extractorIndexMap[i] = -1;
                missingFeatures.add(name);
            }
        }
        if (matchedFeatureCount == 0) {
            throw new IOException("Model has no recognized features for PeerFeatureExtractor");
        }
        boolean exactExtractorMatch = featureNames.equals(expectedFeatures);

        JsonObject thresholdsObj = root.getAsJsonObject("thresholds");
        double shadowThr = thresholdsObj != null && thresholdsObj.has("shadow")
                ? thresholdsObj.get("shadow").getAsDouble() : 0.65;
        double enforceThr = thresholdsObj != null && thresholdsObj.has("enforce")
                ? thresholdsObj.get("enforce").getAsDouble() : 0.95;
        double baseScore = root.has("base_score") ? root.get("base_score").getAsDouble() : 0.0;

        GeoRiskTables geoRiskTables = parseGeoRiskTables(root.getAsJsonObject("geo_risk_tables"));

        JsonArray treesArr = root.getAsJsonArray("trees");
        if (treesArr == null || treesArr.isEmpty()) {
            throw new IOException("Model JSON contains no trees");
        }
        TreeNode[] trees = new TreeNode[treesArr.size()];
        for (int i = 0; i < treesArr.size(); i++) {
            trees[i] = parseNode(treesArr.get(i).getAsJsonObject(), featureNames.size());
        }
        return new PeerScoringModel(
                version, schemaVersion, featureNames,
                extractorIndexMap, exactExtractorMatch, matchedFeatureCount, missingFeatures, expectedFeatures.size(),
                shadowThr, enforceThr, baseScore, sha256, geoRiskTables, trees
        );
    }

    private static GeoRiskTables parseGeoRiskTables(@Nullable JsonObject obj) {
        if (obj == null) {
            return GeoRiskTables.empty();
        }
        double prior = obj.has("default_prior") ? obj.get("default_prior").getAsDouble() : 0.05;
        return new GeoRiskTables(
                prior,
                parseDoubleMap(obj.getAsJsonObject("country")),
                parseDoubleMap(obj.getAsJsonObject("asn")),
                parseDoubleMap(obj.getAsJsonObject("isp"))
        );
    }

    private static Map<String, Double> parseDoubleMap(@Nullable JsonObject obj) {
        if (obj == null) {
            return Map.of();
        }
        Map<String, Double> map = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            map.put(e.getKey(), e.getValue().getAsDouble());
        }
        return Map.copyOf(map);
    }

    private static TreeNode parseNode(JsonObject obj, int numFeatures) throws IOException {
        if (obj.has("v")) {
            return TreeNode.leaf(obj.get("v").getAsDouble());
        }
        int featureIdx = obj.get("f").getAsInt();
        if (featureIdx < 0 || featureIdx >= numFeatures) {
            throw new IOException("Tree split feature index out of bounds: " + featureIdx);
        }
        double threshold = obj.get("t").getAsDouble();
        boolean defaultLeft = !obj.has("d") || obj.get("d").getAsInt() == 1;
        TreeNode left = parseNode(obj.getAsJsonObject("l"), numFeatures);
        TreeNode right = parseNode(obj.getAsJsonObject("r"), numFeatures);
        return TreeNode.split(featureIdx, threshold, defaultLeft, left, right);
    }

    /**
     * Align a raw vector produced by {@link PeerFeatureExtractor} to this model's {@code feature_names}
     * order. Extra extractor features are ignored; missing model features are filled with {@code Float.NaN}.
     */
    public float @NotNull [] alignFromExtractor(float @NotNull [] extracted) {
        if (extracted.length != expectedExtractorFeatureCount) {
            throw new IllegalArgumentException("Expected " + expectedExtractorFeatureCount
                    + " extractor features, got " + extracted.length);
        }
        if (exactExtractorMatch) {
            return extracted;
        }
        float[] aligned = new float[featureNames.size()];
        for (int i = 0; i < extractorIndexMap.length; i++) {
            int srcIdx = extractorIndexMap[i];
            aligned[i] = srcIdx >= 0 ? extracted[srcIdx] : Float.NaN;
        }
        return aligned;
    }

    /**
     * Align a feature vector with arbitrary source feature names to this model's {@code feature_names} order.
     */
    public float @NotNull [] alignFeatures(float @NotNull [] extracted, @NotNull List<String> extractedFeatureNames) {
        if (extracted.length != extractedFeatureNames.size()) {
            throw new IllegalArgumentException("Extracted feature array length " + extracted.length
                    + " does not match feature names length " + extractedFeatureNames.size());
        }
        if (featureNames.equals(extractedFeatureNames)) {
            return extracted;
        }
        Map<String, Integer> srcIndex = new HashMap<>(extractedFeatureNames.size() * 2);
        for (int i = 0; i < extractedFeatureNames.size(); i++) {
            srcIndex.put(extractedFeatureNames.get(i), i);
        }
        float[] aligned = new float[featureNames.size()];
        Arrays.fill(aligned, Float.NaN);
        for (int i = 0; i < featureNames.size(); i++) {
            Integer idx = srcIndex.get(featureNames.get(i));
            if (idx != null) {
                aligned[i] = extracted[idx];
            }
        }
        return aligned;
    }

    /**
     * Build an aligned feature vector from a name-keyed map (missing/null values become {@code Float.NaN}).
     */
    public float @NotNull [] alignFeaturesByName(@NotNull Map<String, ? extends Number> featuresByName) {
        float[] aligned = new float[featureNames.size()];
        for (int i = 0; i < featureNames.size(); i++) {
            Number val = featuresByName.get(featureNames.get(i));
            aligned[i] = val == null ? Float.NaN : val.floatValue();
        }
        return aligned;
    }

    public double predictProbaByName(@NotNull Map<String, ? extends Number> featuresByName) {
        return predictProba(alignFeaturesByName(featuresByName));
    }

    public @NotNull List<FeatureContribution> explainTopFeaturesByName(@NotNull Map<String, ? extends Number> featuresByName, int topK) {
        return explainTopFeatures(alignFeaturesByName(featuresByName), topK);
    }

    /**
     * Predict malicious probability in [0, 1]. Matches Python {@code predict_proba_native} and LightGBM
     * {@code Booster.predict} within {@code < 1e-6}.
     */
    public double predictProba(float @NotNull [] features) {
        if (features.length != featureNames.size()) {
            throw new IllegalArgumentException("Expected " + featureNames.size() + " features, got " + features.length);
        }
        double margin = baseScore;
        for (TreeNode tree : trees) {
            margin += evalTree(tree, features);
        }
        return sigmoid(margin);
    }

    /**
     * Lightweight path-based feature contribution ranking for human-readable ban explanations.
     */
    public @NotNull List<FeatureContribution> explainTopFeatures(float @NotNull [] features, int topK) {
        double[] positiveContributions = new double[featureNames.size()];
        for (TreeNode tree : trees) {
            double leafVal = evalTree(tree, features);
            if (leafVal <= 0.0) {
                continue;
            }
            TreeNode curr = tree;
            int depth = 0;
            while (!curr.isLeaf) {
                depth++;
                curr = nextChild(curr, features);
            }
            if (depth == 0) {
                continue;
            }
            double perSplitShare = leafVal / depth;
            curr = tree;
            while (!curr.isLeaf) {
                positiveContributions[curr.featureIndex] += perSplitShare;
                curr = nextChild(curr, features);
            }
        }
        List<FeatureContribution> list = new ArrayList<>();
        for (int i = 0; i < featureNames.size(); i++) {
            if (positiveContributions[i] > 0.0) {
                list.add(new FeatureContribution(featureNames.get(i), positiveContributions[i], features[i]));
            }
        }
        list.sort(Comparator.comparingDouble(FeatureContribution::contribution).reversed());
        return list.size() > topK ? list.subList(0, topK) : list;
    }

    private static double evalTree(TreeNode root, float[] features) {
        TreeNode curr = root;
        while (!curr.isLeaf) {
            curr = nextChild(curr, features);
        }
        return curr.leafValue;
    }

    private static TreeNode nextChild(TreeNode node, float[] features) {
        double val = features[node.featureIndex];
        if (Double.isNaN(val)) {
            return node.defaultLeft ? node.left : node.right;
        }
        return val <= node.threshold ? node.left : node.right;
    }

    private static double sigmoid(double x) {
        if (x >= 0.0) {
            double z = Math.exp(-x);
            return 1.0 / (1.0 + z);
        }
        double z = Math.exp(x);
        return z / (1.0 + z);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record FeatureContribution(String featureName, double contribution, float rawValue) {
    }

    private static final class TreeNode {
        final boolean isLeaf;
        final double leafValue;
        final int featureIndex;
        final double threshold;
        final boolean defaultLeft;
        final TreeNode left;
        final TreeNode right;

        private TreeNode(boolean isLeaf, double leafValue, int featureIndex, double threshold,
                         boolean defaultLeft, TreeNode left, TreeNode right) {
            this.isLeaf = isLeaf;
            this.leafValue = leafValue;
            this.featureIndex = featureIndex;
            this.threshold = threshold;
            this.defaultLeft = defaultLeft;
            this.left = left;
            this.right = right;
        }

        static TreeNode leaf(double value) {
            return new TreeNode(true, value, -1, 0.0, true, null, null);
        }

        static TreeNode split(int featureIndex, double threshold, boolean defaultLeft, TreeNode left, TreeNode right) {
            return new TreeNode(false, 0.0, featureIndex, threshold, defaultLeft, left, right);
        }
    }
}
