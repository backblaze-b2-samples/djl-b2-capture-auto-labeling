package com.backblaze.labs.capture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Settings from the environment, falling back to a gitignored {@code .env} in the working directory.
 * Standard names: B2_APPLICATION_KEY_ID, B2_APPLICATION_KEY, B2_BUCKET_NAME, B2_REGION.
 * Application settings: B2_WORK_PREFIX, B2_MODEL_NAME, B2_MODEL_SHA1, B2_POLL_SECONDS,
 * B2_DETECTION_THRESHOLD, B2_CACHE_DIR, B2_WEBHOOK_SECRET, B2_WEBHOOK_PORT.
 */
public final class Config {
    /** Sample identifier sent as the user agent on every B2 client. */
    public static final String USER_AGENT = "b2ai-djl-capture-auto-labeling";
    /** SHA-1 of the pinned RT-DETR r18vd ONNX export (onnx-community/rtdetr_r18vd, revision f2bee744). */
    public static final String PINNED_MODEL_SHA1 = "836f37201b5f00bee72b1901329dc7c89fc1183f";

    public final String keyId;
    public final String key;
    public final String bucket;
    public final String region;
    /** Everything the sample reads or writes lives under this prefix; empty or ends with "/". */
    public final String workPrefix;
    public final String modelName;
    public final String modelSha1;
    public final int pollSeconds;
    public final double threshold;
    public final Path cacheDir;
    public final String webhookSecret;
    public final int webhookPort;

    private final Map<String, String> raw;

    private Config(Map<String, String> v) throws CaptureException {
        raw = Map.copyOf(v);
        keyId = need(v, "B2_APPLICATION_KEY_ID");
        key = need(v, "B2_APPLICATION_KEY");
        bucket = need(v, "B2_BUCKET_NAME");
        region = v.getOrDefault("B2_REGION", "");
        String wp = v.getOrDefault("B2_WORK_PREFIX", "");
        if (!wp.isEmpty() && !wp.endsWith("/")) wp += "/";
        workPrefix = wp;
        modelName = v.getOrDefault("B2_MODEL_NAME", "models/rtdetr_r18vd/model.onnx");
        modelSha1 = v.getOrDefault("B2_MODEL_SHA1", PINNED_MODEL_SHA1).toLowerCase();
        pollSeconds = intOf(v, "B2_POLL_SECONDS", 5);
        try {
            threshold = Double.parseDouble(v.getOrDefault("B2_DETECTION_THRESHOLD", "0.5").trim());
        } catch (NumberFormatException e) {
            throw new CaptureException(CaptureException.CONFIG, "B2_DETECTION_THRESHOLD must be a number between 0 and 1");
        }
        if (!(threshold > 0 && threshold < 1)) throw new CaptureException(CaptureException.CONFIG, "B2_DETECTION_THRESHOLD must be between 0 and 1");
        cacheDir = Path.of(v.getOrDefault("B2_CACHE_DIR", ".local/cache"));
        webhookSecret = v.getOrDefault("B2_WEBHOOK_SECRET", "");
        webhookPort = intOf(v, "B2_WEBHOOK_PORT", 8080);
        if (pollSeconds < 1) throw new CaptureException(CaptureException.CONFIG, "B2_POLL_SECONDS must be at least 1");
        if (webhookPort < 0 || webhookPort > 65535) throw new CaptureException(CaptureException.CONFIG, "B2_WEBHOOK_PORT must be between 0 and 65535");
    }

    public static Config load() throws CaptureException {
        Map<String, String> v = new HashMap<>(readDotEnv(Path.of(".env")));
        v.putAll(System.getenv());
        return new Config(v);
    }

    public static Config of(Map<String, String> values) throws CaptureException { return new Config(values); }

    /** The same settings with a different work prefix (used by the demo and the tests for their isolated prefix). */
    public Config withWorkPrefix(String prefix) throws CaptureException {
        Map<String, String> v = new HashMap<>(raw);
        v.put("B2_WORK_PREFIX", prefix);
        return new Config(v);
    }

    public String capturePrefix() { return workPrefix + "capture/"; }

    public String batchPrefix(String batchId) { return capturePrefix() + batchId + "/"; }

    public String statePath() { return workPrefix + "state/worker.json"; }

    public String modelObject() { return workPrefix + modelName; }

    private static String need(Map<String, String> v, String name) throws CaptureException {
        String s = v.get(name);
        if (s == null || s.isBlank()) {
            throw new CaptureException(CaptureException.CONFIG, name + " is not set; copy .env.example to .env and fill it in");
        }
        return s.trim();
    }

    private static int intOf(Map<String, String> v, String name, int dflt) throws CaptureException {
        try {
            return Integer.parseInt(v.getOrDefault(name, Integer.toString(dflt)).trim());
        } catch (NumberFormatException e) {
            throw new CaptureException(CaptureException.CONFIG, name + " must be a whole number");
        }
    }

    private static Map<String, String> readDotEnv(Path p) {
        Map<String, String> out = new HashMap<>();
        if (!Files.isRegularFile(p)) return out;
        try {
            for (String raw : Files.readAllLines(p)) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) continue;
                int i = line.indexOf('=');
                String k = line.substring(0, i).strip().replaceFirst("^export\\s+", "");
                String val = line.substring(i + 1).strip();
                if (val.length() >= 2 && (val.startsWith("\"") && val.endsWith("\"") || val.startsWith("'") && val.endsWith("'"))) {
                    val = val.substring(1, val.length() - 1);
                }
                out.put(k, val);
            }
        } catch (IOException e) {
            // an unreadable .env is reported later as a missing setting
        }
        return out;
    }
}
