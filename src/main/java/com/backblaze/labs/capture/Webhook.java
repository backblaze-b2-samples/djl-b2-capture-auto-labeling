package com.backblaze.labs.capture;

import com.backblaze.b2.client.exceptions.B2SignatureVerificationException;
import com.backblaze.b2.client.structures.B2EventNotification;
import com.backblaze.b2.client.structures.B2EventNotificationEvent;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Set;

/**
 * Optional Event Notifications entry point. Signatures are verified with the SDK's
 * {@code B2EventNotification.parse(body, signature, secret)}; unverified requests get 401 and change nothing.
 * A verified event only prompts the worker to scan now, through the same path as polling, so duplicate
 * deliveries are harmless.
 */
public final class Webhook implements AutoCloseable {
    public static final String SIGNATURE_HEADER = "X-Bz-Event-Notification-Signature";

    private final HttpServer server;
    private static final int REMEMBER_EVENTS = 10_000;
    private final Set<String> seen = java.util.Collections.newSetFromMap(java.util.Collections.synchronizedMap(
        new java.util.LinkedHashMap<String, Boolean>() {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) { return size() > REMEMBER_EVENTS; }
        }));

    public Webhook(int port, String secret, java.util.function.Consumer<String> onObject, java.io.PrintStream log) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/b2-events", ex -> {
            try {
                if (!"POST".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); return; }
                byte[] body = ex.getRequestBody().readNBytes(1_000_000);
                String sig = ex.getRequestHeaders().getFirst(SIGNATURE_HEADER);
                B2EventNotification n;
                try {
                    n = B2EventNotification.parse(body, sig == null ? "" : sig, secret);
                } catch (B2SignatureVerificationException e) {
                    log.println("webhook: rejected a request with an invalid signature");
                    ex.sendResponseHeaders(401, -1);
                    return;
                } catch (Exception e) {
                    ex.sendResponseHeaders(400, -1);
                    return;
                }
                for (B2EventNotificationEvent ev : n.getEvents()) {
                    if (!seen.add(ev.getEventId())) { log.println("webhook: duplicate event ignored"); continue; }
                    onObject.accept(ev.getObjectName());
                }
                ex.sendResponseHeaders(200, -1);
            } finally {
                ex.close();
            }
        });
    }

    public int port() { return server.getAddress().getPort(); }

    public void start() { server.start(); }

    @Override public void close() { server.stop(0); }
}
