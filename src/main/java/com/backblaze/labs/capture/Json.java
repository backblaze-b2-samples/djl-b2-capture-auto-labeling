package com.backblaze.labs.capture;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Shared JSON shapes. Output is deterministic (no timestamps) so replaying a frame writes identical bytes. */
final class Json {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    record Model(String name, String sha1) {}

    record Source(String name, String sha1) {}

    record FrameResult(String batch, String frameId, Source source, Model model, int count, List<Detection> detections) {}

    record Entry(String id, String name, String sha1) {}

    record Descriptor(String batch, List<Entry> frames) {}

    record ManifestEntry(String frameId, String frame, String frameSha1, String detections, String detectionsSha1, int count) {}

    record Manifest(String batch, Model model, String descriptorSha1, List<ManifestEntry> entries) {}

    record State(String cursor, List<String> finalized) {}

    private Json() {}

    static byte[] write(Object o) { return (GSON.toJson(o) + "\n").getBytes(StandardCharsets.UTF_8); }

    static Descriptor checked(Descriptor d) throws CaptureException {
        if (d.frames() == null || d.frames().isEmpty()) throw new CaptureException(CaptureException.BATCH, "descriptor lists no frames");
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (Entry e : d.frames()) {
            if (e == null || blank(e.id()) || blank(e.name()) || blank(e.sha1())) {
                throw new CaptureException(CaptureException.BATCH, "descriptor has a frame entry without id, name or sha1");
            }
            if (e.name().contains("/") || e.name().contains("..")) {
                throw new CaptureException(CaptureException.BATCH, "descriptor frame name must be a plain file name");
            }
            if (!ids.add(e.id())) throw new CaptureException(CaptureException.BATCH, "descriptor repeats frame id " + e.id());
        }
        return d;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    static <T> T read(byte[] data, Class<T> type) throws CaptureException {
        try {
            T t = GSON.fromJson(new String(data, StandardCharsets.UTF_8), type);
            if (t == null) throw new CaptureException(CaptureException.BATCH, "empty " + type.getSimpleName() + " JSON");
            return t;
        } catch (com.google.gson.JsonParseException e) {
            throw new CaptureException(CaptureException.BATCH, "invalid " + type.getSimpleName() + " JSON", e);
        }
    }
}
