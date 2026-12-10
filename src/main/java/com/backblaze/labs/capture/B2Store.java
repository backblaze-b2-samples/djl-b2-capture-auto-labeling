package com.backblaze.labs.capture;

import com.backblaze.b2.client.B2StorageClient;
import com.backblaze.b2.client.B2StorageClientFactory;
import com.backblaze.b2.client.contentSources.B2ByteArrayContentSource;
import com.backblaze.b2.client.exceptions.B2Exception;
import com.backblaze.b2.client.exceptions.B2ForbiddenException;
import com.backblaze.b2.client.exceptions.B2NotFoundException;
import com.backblaze.b2.client.exceptions.B2UnauthorizedException;
import com.backblaze.b2.client.structures.B2Bucket;
import com.backblaze.b2.client.structures.B2FileVersion;
import com.backblaze.b2.client.structures.B2GetDownloadAuthorizationRequest;
import com.backblaze.b2.client.structures.B2ListFileNamesRequest;
import com.backblaze.b2.client.structures.B2UploadFileRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only B2 client in the sample: the official b2-sdk-java native API. The user agent is set where
 * the client is created, so every call carries it.
 */
public final class B2Store implements AutoCloseable {
    private final B2StorageClient client;
    private final B2Bucket bucket;
    private final List<B2FileVersion> written = new ArrayList<>();
    private volatile boolean trackWrites;
    private volatile java.io.PrintStream progress = System.out;
    private static final int PROGRESS_FROM_BYTES = 1_000_000;
    private static final long PROGRESS_EVERY_MS = 3000;

    public B2Store(Config config) throws CaptureException {
        try {
            client = B2StorageClientFactory.createDefaultFactory().create(config.keyId, config.key, Config.USER_AGENT);
            bucket = client.getBucketOrNullByName(config.bucket);
        } catch (B2Exception e) {
            throw wrap("could not connect to B2", e);
        }
        if (bucket == null) {
            throw new CaptureException(CaptureException.B2, "bucket not found or not visible to this key (check B2_BUCKET_NAME and the key's bucket scope)");
        }
    }

    /** Remember every version written so {@link #deleteWritten()} can remove them (demo and tests only; a service must not). */
    public B2Store trackWrites() { trackWrites = true; return this; }

    public B2Store progressTo(java.io.PrintStream out) { progress = out; return this; }

    public String bucketName() { return bucket.getBucketName(); }

    /** Uploads with uploadSmallFile and remembers the exact version written, for {@link #deleteWritten()}. */
    public B2FileVersion upload(String name, byte[] data, String contentType) throws CaptureException {
        try {
            B2UploadFileRequest.Builder b = B2UploadFileRequest.builder(bucket.getBucketId(), name, contentType,
                B2ByteArrayContentSource.build(data));
            if (data.length >= PROGRESS_FROM_BYTES && progress != null) {
                String shortName = name.substring(name.lastIndexOf('/') + 1);
                long total = data.length;
                long[] last = {System.currentTimeMillis()};
                progress.printf("uploading %s (%d MB)%n", shortName, total / 1_000_000);
                b.setListener(p -> {
                    long now = System.currentTimeMillis();
                    if (now - last[0] >= PROGRESS_EVERY_MS) {
                        last[0] = now;
                        progress.printf("uploading %s: %d%%%n", shortName, 100 * p.getBytesSoFar() / Math.max(1, total));
                    }
                });
            }
            B2FileVersion v = client.uploadSmallFile(b.build());
            if (data.length >= PROGRESS_FROM_BYTES && progress != null) progress.printf("uploading %s: 100%%%n", name.substring(name.lastIndexOf('/') + 1));
            if (trackWrites) synchronized (written) { written.add(v); }
            return v;
        } catch (B2Exception e) {
            throw wrap("upload of " + name + " failed", e);
        }
    }

    public byte[] download(String name) throws CaptureException {
        try {
            ProgressSink sink = new ProgressSink(name.substring(name.lastIndexOf('/') + 1), progress);
            client.downloadByName(bucket.getBucketName(), name, sink);
            return sink.bytes();
        } catch (B2Exception e) {
            throw wrap("download of " + name + " failed", e);
        }
    }

    /** File info by name, or null when the object does not exist. */
    public B2FileVersion infoOrNull(String name) throws CaptureException {
        try {
            return client.getFileInfoByName(bucket.getBucketName(), name);
        } catch (B2NotFoundException e) {
            return null;
        } catch (B2Exception e) {
            throw wrap("lookup of " + name + " failed", e);
        }
    }

    /** All current object names and versions under a prefix, name to file version. */
    public Map<String, B2FileVersion> list(String prefix) throws CaptureException {
        try {
            Map<String, B2FileVersion> out = new LinkedHashMap<>();
            for (B2FileVersion v : client.fileNames(B2ListFileNamesRequest.builder(bucket.getBucketId()).setPrefix(prefix).build())) {
                out.put(v.getFileName(), v);
            }
            return out;
        } catch (B2Exception e) {
            throw wrap("listing " + prefix + " failed", e);
        }
    }

    /** Names of the batch folders directly under {@code prefix} (one cheap delimiter listing, no file contents). */
    public List<String> listFolders(String prefix) throws CaptureException {
        try {
            List<String> out = new ArrayList<>();
            for (B2FileVersion v : client.fileNames(B2ListFileNamesRequest.builder(bucket.getBucketId()).setPrefix(prefix).setDelimiter("/").build())) {
                String n = v.getFileName();
                if (n.endsWith("/")) out.add(n.substring(prefix.length(), n.length() - 1));
            }
            return out;
        } catch (B2Exception e) {
            throw wrap("listing " + prefix + " failed", e);
        }
    }

    /** A time-limited read token for names under {@code prefix}; not an application key. */
    public String downloadToken(String prefix, int seconds) throws CaptureException {
        try {
            return client.getDownloadAuthorization(
                B2GetDownloadAuthorizationRequest.builder(bucket.getBucketId(), prefix, seconds).build()).getAuthorizationToken();
        } catch (B2Exception e) {
            throw wrap("could not get a download authorization (does the key have shareFiles?)", e);
        }
    }

    /** Base URL for downloads, as reported by the SDK for this account. */
    public String downloadBaseUrl() throws CaptureException {
        try {
            return client.getAccountAuthorization().getDownloadUrl();
        } catch (B2Exception e) {
            throw wrap("could not read the download URL", e);
        }
    }

    /** Deletes only the exact versions this store wrote. Returns how many were removed. */
    public int deleteWritten() {
        int n = 0;
        List<B2FileVersion> copy;
        synchronized (written) { copy = new ArrayList<>(written); written.clear(); }
        for (B2FileVersion v : copy) {
            try {
                client.deleteFileVersion(v);
                n++;
            } catch (B2Exception e) {
                System.err.println("cleanup: could not delete " + v.getFileName() + " (" + e.getStatus() + ")");
            }
        }
        return n;
    }

    /** Reads a download into memory, printing a percentage every few seconds for objects of 1 MB or more. */
    private static final class ProgressSink implements com.backblaze.b2.client.contentHandlers.B2ContentSink {
        private final String shortName;
        private final java.io.PrintStream out;
        private byte[] result = new byte[0];

        ProgressSink(String shortName, java.io.PrintStream out) { this.shortName = shortName; this.out = out; }

        @Override public void readContent(com.backblaze.b2.client.contentSources.B2Headers headers, java.io.InputStream in) throws java.io.IOException {
            long total = headers.getContentLength();
            boolean show = out != null && total >= PROGRESS_FROM_BYTES;
            if (show) out.printf("downloading %s (%d MB)%n", shortName, total / 1_000_000);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream((int) Math.max(32, Math.min(total, 1 << 30)));
            byte[] chunk = new byte[64 * 1024];
            long last = System.currentTimeMillis();
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                long now = System.currentTimeMillis();
                if (show && now - last >= PROGRESS_EVERY_MS) {
                    last = now;
                    out.printf("downloading %s: %d%%%n", shortName, 100L * buf.size() / Math.max(1, total));
                }
            }
            if (show) out.printf("downloading %s: 100%%%n", shortName);
            result = buf.toByteArray();
        }

        byte[] bytes() { return result; }
    }

    private static CaptureException wrap(String what, B2Exception e) {
        String kind = e instanceof B2UnauthorizedException ? "not authorized (check the key id and key)"
            : e instanceof B2ForbiddenException ? "forbidden (the key lacks a capability or the prefix is outside its scope)"
            : "B2 status " + e.getStatus() + " " + e.getCode();
        return new CaptureException(CaptureException.B2, what + ": " + kind, e);
    }

    @Override public void close() { client.close(); }
}
