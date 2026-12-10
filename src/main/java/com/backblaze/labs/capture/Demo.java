package com.backblaze.labs.capture;

import java.io.PrintStream;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/** A finite end-to-end run under an isolated prefix with a fresh nonce; removes exactly what it wrote. */
public final class Demo {
    private Demo() {}

    public static String nonce() {
        byte[] b = new byte[2];
        new SecureRandom().nextBytes(b);
        return DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now()) + "-" + HexFormat.of().formatHex(b);
    }

    public static void run(Config base, Path modelFile, Path framesDir, Path outDir, PrintStream out) throws Exception {
        Config c = base.withWorkPrefix("create-sample/djl-b2-capture-auto-labeling/" + nonce() + "/");
        try (B2Store store = new B2Store(c).trackWrites()) {
            try {
                out.println("stage 1/5: uploading the pinned model");
                Producer.uploadModel(c, store, modelFile);
                Path dir = ModelLoader.ensure(c, store);
                out.println("stage 2/5: model verified (SHA-1 matches the pin); starting the worker");
                try (Detector detector = new Detector(dir, c.threshold)) {
                    Worker worker = new Worker(c, store, detector, out);
                    Thread t = new Thread(() -> {
                        try { worker.runForever(); } catch (Exception e) { out.println("worker stopped: " + e.getMessage()); }
                    });
                    t.setDaemon(true);
                    t.start();
                    try {
                    out.println("stage 3/5: uploading a batch (frames out of order, descriptor last)");
                    Producer.uploadBatch(c, store, "demo-batch", framesDir, out);
                    out.println("stage 4/5: waiting for the manifest");
                    long deadline = System.currentTimeMillis() + 300_000;
                    while (store.infoOrNull(c.batchPrefix("demo-batch") + "manifest.json") == null) {
                        if (System.currentTimeMillis() > deadline) throw new CaptureException(CaptureException.BATCH, "no manifest within 5 minutes");
                        Thread.sleep(1000);
                    }
                    } finally {
                        worker.stop();
                        t.join(30_000);
                    }
                }
                out.println("stage 5/5: handing off the batch to a key-less consumer");
                Handoff.Grant g = Handoff.issue(c, store, "demo-batch", 120);
                int n = new Consumer().fetch(g, outDir);
                out.printf("consumer verified %d frame(s) and their detections into %s (token lifetime %ds, never printed)%n", n, outDir, g.validSeconds());
                Json.Manifest m = Json.read(java.nio.file.Files.readAllBytes(outDir.resolve("manifest.json")), Json.Manifest.class);
                for (Json.ManifestEntry e : m.entries()) out.printf("  %s: %d detection(s)%n", e.frameId(), e.count());
            } finally {
                out.println("cleanup: removed " + store.deleteWritten() + " object(s) written by this run");
            }
        }
    }
}
