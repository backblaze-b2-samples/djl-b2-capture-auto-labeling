package com.backblaze.labs.capture;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Opt-in (B2_WEBHOOK_TESTS=1). Events are signed here with a throwaway secret: this checks the sample's
 * signature handling, and is NOT evidence that real Event Notifications from B2 reach it.
 */
@EnabledIfEnvironmentVariable(named = "B2_WEBHOOK_TESTS", matches = "1")
class WebhookTest {
    static final String SECRET = "test-only-secret";

    static String sign(String body, String secret) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "v1=" + HexFormat.of().formatHex(m.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    static String body(String eventId, String object) {
        return "{\"events\":[{\"eventVersion\":1,\"eventId\":\"" + eventId + "\",\"eventTimestamp\":1700000000000,"
            + "\"eventType\":\"b2:ObjectCreated:Upload\",\"accountId\":\"a\",\"bucketId\":\"b\",\"bucketName\":\"bk\","
            + "\"objectName\":\"" + object + "\",\"objectSize\":10,\"objectVersionId\":\"v\",\"matchedRuleName\":\"r\"}]}";
    }

    static int post(Webhook w, String body, String sig) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + w.port() + "/b2-events"))
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (sig != null) b.header(Webhook.SIGNATURE_HEADER, sig);
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test void validSignatureAcceptedTamperedRejectedDuplicateIgnored() throws Exception {
        List<String> got = new ArrayList<>();
        try (Webhook w = new Webhook(0, SECRET, got::add, System.out)) {
            w.start();
            String ok = body("e1", "capture/b1/frames/a.jpg");
            assertEquals(200, post(w, ok, sign(ok, SECRET)));
            assertEquals(List.of("capture/b1/frames/a.jpg"), got);
            assertEquals(200, post(w, ok, sign(ok, SECRET)), "a duplicate delivery is acknowledged");
            assertEquals(1, got.size(), "but is not processed twice");
            String tampered = ok.replace("a.jpg", "evil.jpg");
            assertEquals(401, post(w, tampered, sign(ok, SECRET)));
            assertEquals(401, post(w, ok, sign(ok, "wrong-secret")));
            assertEquals(401, post(w, ok, null));
            assertEquals(1, got.size());
        }
    }
}
