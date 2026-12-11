package com.backblaze.labs.capture;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Downstream side of the handoff. It holds only a download token, never an application key, so it
 * cannot build an SDK client: it makes plain HTTPS GETs with the token in the Authorization header
 * (never in the URL). This is the sample's one call outside the SDK; the SDK has no way to attach a
 * download authorization to {@code downloadByName}.
 */
public final class Consumer {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    /** Downloads a finished batch into {@code outDir}, verifying every checksum against its manifest. Returns the frame count. */
    public int fetch(Handoff.Grant grant, Path outDir) throws CaptureException {
        Json.Manifest m = Json.read(get(grant, "manifest.json"), Json.Manifest.class);
        try {
            Files.createDirectories(outDir.resolve("frames"));
            Files.createDirectories(outDir.resolve("detections"));
            Files.write(outDir.resolve("manifest.json"), Json.write(m));
        } catch (IOException e) {
            throw new CaptureException(CaptureException.CONFIG, "cannot write to " + outDir, e);
        }
        int n = 0;
        for (Json.ManifestEntry e : m.entries()) {
            byte[] frame = get(grant, e.frame());
            byte[] det = get(grant, e.detections());
            if (!Sha1.of(frame).equalsIgnoreCase(e.frameSha1()) || !Sha1.of(det).equalsIgnoreCase(e.detectionsSha1())) {
                throw new CaptureException(CaptureException.BATCH, "checksum mismatch for frame " + e.frameId() + "; the batch is not intact");
            }
            Path f = confined(outDir, e.frame());
            Path d = confined(outDir, e.detections());
            try {
                Files.write(f, frame);
                Files.write(d, det);
            } catch (IOException ex) {
                throw new CaptureException(CaptureException.CONFIG, "cannot write to " + outDir, ex);
            }
            n++;
        }
        return n;
    }

    /** One authorized GET of a name relative to the granted prefix, or of an absolute name when {@code relative} is false. */
    public byte[] get(Handoff.Grant grant, String relativeName) throws CaptureException {
        return getAbsolute(grant, grant.prefix() + relativeName);
    }

    public byte[] getAbsolute(Handoff.Grant grant, String fullName) throws CaptureException {
        if (grant == null || blank(grant.bucket()) || blank(grant.prefix()) || blank(grant.token())) {
            throw new CaptureException(CaptureException.CONFIG, "the grant must have a downloadUrl, bucket, prefix and token");
        }
        if (grant.downloadUrl() == null || !grant.downloadUrl().startsWith("https://")) {
            throw new CaptureException(CaptureException.CONFIG, "the grant's download URL must be https:// so the token is never sent in clear");
        }
        StringBuilder path = new StringBuilder(grant.downloadUrl()).append("/file/").append(enc(grant.bucket()));
        for (String seg : fullName.split("/")) path.append('/').append(enc(seg));
        HttpRequest req = HttpRequest.newBuilder(URI.create(path.toString())).timeout(Duration.ofSeconds(60))
            .header("Authorization", grant.token()).header("User-Agent", Config.USER_AGENT).GET().build();
        try {
            HttpResponse<byte[]> r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() == 401 || r.statusCode() == 403) {
                throw new CaptureException(CaptureException.TOKEN, "download refused (HTTP " + r.statusCode() + "): the token is expired or does not cover that name");
            }
            if (r.statusCode() != 200) {
                throw new CaptureException(CaptureException.B2, "download failed with HTTP " + r.statusCode());
            }
            return r.body();
        } catch (IOException e) {
            throw new CaptureException(CaptureException.B2, "download failed: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CaptureException(CaptureException.B2, "download interrupted", e);
        }
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static Path confined(Path root, String rel) throws CaptureException {
        Path p = root.resolve(rel).normalize();
        if (!p.startsWith(root.normalize())) throw new CaptureException(CaptureException.BATCH, "manifest names a path outside the output directory");
        return p;
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
}
