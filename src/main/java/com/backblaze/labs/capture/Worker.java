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
import java.util.regex.Pattern;

/**
 * Polls the capture prefix with {@code fileNames}, runs the detector on each new frame, writes
 * per-frame detections next to the images and writes {@code manifest.json} last, once the producer's
 * descriptor is satisfied. Names are deterministic, so replaying after a crash is idempotent.
 */
public final class Worker {
    private static final long MAX_FRAME_BYTES = 25_000_000;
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
        long backoff = 0;
        while (!stop) {
            int done;
            try {
                done = pass(true);
                backoff = 0;
            } catch (CaptureException e) {
                if (e.exitCode() != CaptureException.B2) throw e;
                backoff = Math.min(60, Math.max(1, backoff * 2));
                log.printf("B2 error, retrying in %ds: %s%n", backoff, e.getMessage());
                for (long t = 0; t < backoff * 5 && !stop; t++) Thread.sleep(200);
                continue;
            }
            long deadline = System.currentTimeMillis() + config.pollSeconds * 1000L;
            while (!stop && System.currentTimeMillis() < deadline && (done == 0 && hinted.isEmpty())) Thread.sleep(200);
            hinted.clear();
        }
    }

    /** One full scan from the prefix start (so late arrivals that sort earlier are still found). Returns frames processed. Throws on any failure. */
    public int runPass() throws CaptureException { return pass(false); }

    /** The continuous service's pass: a failing batch is logged and skipped, other batches still run. */
    int runTolerantPass() throws CaptureException { return pass(true); }

    private static final long RETRY_FAILED_MS = 60_000;
    private final Set<String> reported = new HashSet<>();
    private final Map<String, Long> failedUntil = new java.util.HashMap<>();

    int hintedCount() { return hinted.size(); }

    /**
     * A tolerant pass (the continuous service) logs one line for a batch that fails for its own reasons (bad frame,
     * descriptor mismatch) and carries on with the other batches; B2 errors always propagate so the caller can back off.
     */
    private int pass(boolean tolerant) throws CaptureException {
        Json.State state = loadState();
        List<String> done = new ArrayList<>(state.finalized());
        Set<String> finalized = new HashSet<>(done);
        String[] cursor = {state.cursor()};
        int processed = 0;
        // Batch folders come from one delimiter listing; finished batches are skipped without listing their files.
        for (String batch : new TreeSet<>(store.listFolders(config.capturePrefix()))) {
            if (stop) break;
            if (finalized.contains(batch)) continue;
            if (tolerant && failedUntil.getOrDefault(batch, 0L) > System.currentTimeMillis()) continue;   // back off a failing batch
            try {
                processed += processBatch(batch, cursor, done);
                failedUntil.remove(batch);
            } catch (CaptureException | RuntimeException ex) {
                CaptureException e = ex instanceof CaptureException c ? c
                    : new CaptureException(CaptureException.BATCH, "unreadable batch data (" + ex.getClass().getSimpleName() + ")", ex);
                if (!tolerant && ex instanceof RuntimeException r) throw r;      // strict mode keeps the original failure
                if (!tolerant || e.exitCode() == CaptureException.B2) throw e;
                failedUntil.put(batch, System.currentTimeMillis() + RETRY_FAILED_MS);
                if (reported.add(batch + "|" + e.getMessage())) log.printf("batch %s skipped for now: %s%n", batch, e.getMessage());
            }
        }
        return processed;
    }

    private int processBatch(String batch, String[] cursor, List<String> done) throws CaptureException {
        String prefix = config.batchPrefix(batch);
        Map<String, B2FileVersion> names = store.list(prefix);
        List<B2FileVersion> fs = new ArrayList<>();
        for (Map.Entry<String, B2FileVersion> e : names.entrySet()) {
            // Only images directly under frames/ are inferred; detections/, the descriptor, the manifest and state are never inputs.
            String rel = e.getKey().substring(prefix.length());
            if (rel.startsWith("frames/") && rel.indexOf('/', 7) < 0 && FRAME_EXT.matcher(rel).find()) fs.add(e.getValue());
        }
        Set<String> stems = new HashSet<>();
        for (B2FileVersion f : fs) {
            if (!stems.add(frameId(f.getFileName()))) throw new CaptureException(CaptureException.BATCH, "two frames share the id " + frameId(f.getFileName()));
        }
        int processed = 0;
        int i = 0;
        for (B2FileVersion f : fs) {
            i++;
            if (stop) break;
            if (names.containsKey(detectionName(batch, f.getFileName()))) continue;   // durable result already exists (replay)
            inferFrame(batch, f, i, fs.size());
            cursor[0] = f.getFileName();
            processed++;
        }
        boolean finished = !stop && finalizeBatch(batch);
        if (finished) done.add(batch);
        // One checkpoint per batch pass, after every output in it is durable: fewer hidden object versions than per frame.
        // A crash before it loses nothing, because each result object already exists and is skipped on replay.
        if (processed > 0 || finished) saveState(new Json.State(cursor[0], done));
        return processed;
    }

    private void inferFrame(String batch, B2FileVersion frame, int index, int total) throws CaptureException {
        if (frame.getContentLength() > MAX_FRAME_BYTES) {
            throw new CaptureException(CaptureException.BATCH, "frame " + frame.getFileName() + " is larger than " + MAX_FRAME_BYTES / 1_000_000 + " MB");
        }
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
        Json.Descriptor desc = Json.checked(Json.read(descBytes, Json.Descriptor.class));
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
        Json.State s;
        try {
            s = Json.read(store.download(config.statePath()), Json.State.class);
        } catch (CaptureException e) {
            if (e.exitCode() != CaptureException.BATCH) throw e;
            log.println("state/worker.json is unreadable; rescanning from scratch (results already written are kept)");
            return new Json.State("", List.of());
        }
        return new Json.State(s.cursor() == null ? "" : s.cursor(), s.finalized() == null ? List.of() : s.finalized());
    }

    private void saveState(Json.State s) throws CaptureException {
        store.upload(config.statePath(), Json.write(s), "application/json");
    }
}
