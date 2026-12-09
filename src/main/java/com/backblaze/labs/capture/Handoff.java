package com.backblaze.labs.capture;

/**
 * Prefix-scoped, time-limited download authorization for a finished batch. The grant carries a token
 * and no application key. It is issued only for a batch whose manifest exists.
 */
public final class Handoff {
    public static final int MAX_SECONDS = 3600;

    /** What a downstream consumer needs. {@code token} is a secret: print it only through the handoff command. */
    public record Grant(String downloadUrl, String bucket, String prefix, String token, int validSeconds) {}

    private Handoff() {}

    public static Grant issue(Config config, B2Store store, String batchId, int seconds) throws CaptureException {
        if (!batchId.matches("[A-Za-z0-9._-]+")) {
            throw new CaptureException(CaptureException.CONFIG, "batch id may only use letters, digits, dot, dash and underscore");
        }
        if (seconds < 1 || seconds > MAX_SECONDS) {
            throw new CaptureException(CaptureException.CONFIG, "token lifetime must be between 1 and " + MAX_SECONDS + " seconds");
        }
        String prefix = config.batchPrefix(batchId);
        if (store.infoOrNull(prefix + "manifest.json") == null) {
            throw new CaptureException(CaptureException.BATCH, "batch " + batchId + " has no manifest yet; it is not complete");
        }
        return new Grant(store.downloadBaseUrl(), store.bucketName(), prefix, store.downloadToken(prefix, seconds), seconds);
    }
}
