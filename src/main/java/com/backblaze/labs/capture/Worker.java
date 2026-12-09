package com.backblaze.labs.capture;

import com.backblaze.b2.client.structures.B2FileVersion;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Polls the capture prefix with {@code fileNames}, runs the detector on each new frame, writes
 * per-frame detections next to the images and writes {@code manifest.json} last, once the producer's
 * descriptor is satisfied. Names are deterministic, so replaying after a crash is idempotent.
 */
public final class Worker {
    private static final Pattern FRAME_EXT = Pattern.compile("(?i)\\.(jpe?g|png)$");

    private final Config config;
    private final B2Store store;
    private final Detector detector;
    private final PrintStream log;
    private final Json.Model model;
    private final ConcurrentLinkedQueue<String> hinted = new ConcurrentLinkedQueue<>();
    private volatile boolean stop;

    public Worker(Config config, B2Store store, Detector detector, PrintStream log) {
        this.config = config;
        this.store = store;
        this.detector = detector;
        this.log = log;
        this.model = new Json.Model(config.modelName, config.modelSha1);
    }

    /** Test hook: stop a worker between writing a detection and checkpointing state. */
    interface Hook { void afterOutputBeforeCheckpoint(String frameName) throws Exception; }

    private volatile Hook hook;

    void setHook(Hook h) { this.hook = h; }

    public void stop() { stop = true; }

    /** A verified webhook event names a frame; it only prompts an immediate pass, the same code path as polling. */
    public void hint(String objectName) { hinted.add(objectName); }

    public void runForever() throws CaptureException, InterruptedException {
        while (!stop) {
            int done = runPass();
            long deadline = System.currentTimeMillis() + config.pollSeconds * 1000L;
            while (!stop && System.currentTimeMillis() < deadline && (done == 0 && hinted.isEmpty())) Thread.sleep(200);
            hinted.clear();
        }
    }

    /** One full scan from the prefix start (so late arrivals that sort earlier are still found). Returns frames processed. */
    public int runPass() throws CaptureException {
        Json.State state = loadState();
        Set<String> finalized = new HashSet<>(state.finalized());
        Map<String, B2FileVersion> names = store.list(config.capturePrefix());
        Map<String, List<B2FileVersion>> frames = new LinkedHashMap<>();
        Set<String> batches = new TreeSet<>();
        Pattern p = Pattern.compile("^" + Pattern.quote(config.capturePrefix()) + "([^/]+)/(frames/[^/]+|descriptor\\.json|manifest\\.json|detections/[^/]+)$");
        for (Map.Entry<String, B2FileVersion> e : names.entrySet()) {
            Matcher m = p.matcher(e.getKey());
            if (!m.matches()) continue;
            batches.add(m.group(1));
            // Only images under frames/ are inferred; detections/, descriptor and manifest are never inputs.
            if (m.group(2).startsWith("frames/") && FRAME_EXT.matcher(e.getKey()).find()) {
                frames.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(e.getValue());
            }
        }
        int processed = 0;
        String cursor = state.cursor();
        List<String> done = new ArrayList<>(finalized);
        for (String batch : batches) {
            if (stop) break;
            if (finalized.contains(batch)) continue;
            List<B2FileVersion> fs = frames.getOrDefault(batch, List.of());
            int i = 0;
            for (B2FileVersion f : fs) {
                i++;
                String detName = detectionName(batch, f.getFileName());
                if (names.containsKey(detName)) continue;     // durable result already exists (replay)
                inferFrame(batch, f, i, fs.size());
                cursor = f.getFileName();
                processed++;
                saveState(new Json.State(cursor, done));      // checkpoint only after the output is durable
            }
            if (finalizeBatch(batch)) {
                done.add(batch);
                saveState(new Json.State(cursor, done));
            }
        }
        return processed;
    }

    private void inferFrame(String batch, B2FileVersion frame, int index, int total) throws CaptureException {
        byte[] bytes = store.download(frame.getFileName());
        String sha1 = Sha1.of(bytes);
        if (!sha1.equals(frame.getContentSha1())) {
            throw new CaptureException(CaptureException.BATCH, "frame " + frame.getFileName() + " did not match its stored SHA-1");
        }
        List<Detection> found;
        try {
            found = detector.detect(bytes);
        } catch (Exception e) {
            throw new CaptureException(CaptureException.BATCH, "detector failed on " + frame.getFileName() + ": " + e.getMessage(), e);
        }
        String id = frameId(frame.getFileName());
        Json.FrameResult r = new Json.FrameResult(batch, id, new Json.Source(frame.getFileName().substring(config.batchPrefix(batch).length()), sha1),
            model, found.size(), found);
        store.upload(detectionName(batch, frame.getFileName()), Json.write(r), "application/json");
        log.printf("batch %s: frame %d/%d %s -> %d detection(s)%n", batch, index, total, id, found.size());
        Hook h = hook;
        if (h != null) {
            try { h.afterOutputBeforeCheckpoint(frame.getFileName()); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new CaptureException(CaptureException.BATCH, "hook: " + e.getMessage(), e); }
        }
    }

    /** Writes manifest.json last, only when every descriptor entry has a verified frame and a durable result. */
    private boolean finalizeBatch(String batch) throws CaptureException {
        String prefix = config.batchPrefix(batch);
        if (store.infoOrNull(prefix + "manifest.json") != null) return true;
        B2FileVersion d = store.infoOrNull(prefix + "descriptor.json");
        if (d == null) return false;
        byte[] descBytes = store.download(prefix + "descriptor.json");
        Json.Descriptor desc = Json.read(descBytes, Json.Descriptor.class);
        List<Json.ManifestEntry> entries = new ArrayList<>();
        int missing = 0;
        for (Json.Entry want : desc.frames()) {
            B2FileVersion fr = store.infoOrNull(prefix + "frames/" + want.name());
            B2FileVersion out = store.infoOrNull(prefix + "detections/" + want.id() + ".json");
            if (fr == null || out == null) { missing++; continue; }
            if (!want.sha1().equalsIgnoreCase(fr.getContentSha1())) {
                throw new CaptureException(CaptureException.BATCH, "batch " + batch + ": frame " + want.name() + " does not match the descriptor's SHA-1");
            }
            Json.FrameResult res = Json.read(store.download(prefix + "detections/" + want.id() + ".json"), Json.FrameResult.class);
            if (!model.sha1().equals(res.model().sha1()) || !want.sha1().equalsIgnoreCase(res.source().sha1())) {
                throw new CaptureException(CaptureException.BATCH, "batch " + batch + ": result for " + want.id() + " does not match the pinned model or frame identity");
            }
            entries.add(new Json.ManifestEntry(want.id(), "frames/" + want.name(), want.sha1(), "detections/" + want.id() + ".json",
                out.getContentSha1(), res.count()));
        }
        if (missing > 0) {
            log.printf("batch %s: waiting for %d of %d frame(s)%n", batch, missing, desc.frames().size());
            return false;
        }
        store.upload(prefix + "manifest.json", Json.write(new Json.Manifest(batch, model, Sha1.of(descBytes), entries)), "application/json");
        log.printf("batch %s: manifest written (%d frames)%n", batch, entries.size());
        return true;
    }

    private String detectionName(String batch, String frameName) {
        return config.batchPrefix(batch) + "detections/" + frameId(frameName) + ".json";
    }

    static String frameId(String name) {
        String base = name.substring(name.lastIndexOf('/') + 1);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private Json.State loadState() throws CaptureException {
        if (store.infoOrNull(config.statePath()) == null) return new Json.State("", List.of());
        Json.State s = Json.read(store.download(config.statePath()), Json.State.class);
        return new Json.State(s.cursor() == null ? "" : s.cursor(), s.finalized() == null ? List.of() : s.finalized());
    }

    private void saveState(Json.State s) throws CaptureException {
        store.upload(config.statePath(), Json.write(s), "application/json");
    }
}
