package com.backblaze.labs.capture;

import static org.junit.jupiter.api.Assertions.*;

import com.backblaze.b2.client.structures.B2FileVersion;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * End to end against a private B2 bucket with the real SDK, DJL and the pinned ONNX model, under an
 * isolated prefix with a fresh nonce. Removes exactly the object versions it wrote. Needs `.env` or B2_* settings.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PipelineTest {
    static Config cfg;
    static B2Store store;
    static Detector detector;
    static final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    static final PrintStream log = new PrintStream(logBytes, true);

    @BeforeAll static void setUp() throws Exception {
        boolean configured = true;
        try { Config.load(); } catch (CaptureException e) { configured = false; }
        org.junit.jupiter.api.Assumptions.assumeTrue(configured, "B2 settings not set: skipping the real-B2 tests");
        cfg = Config.load().withWorkPrefix("create-sample/djl-b2-capture-auto-labeling/" + Demo.nonce() + "/");
        store = new B2Store(cfg).trackWrites();
        Producer.uploadModel(cfg, store, Path.of(".local/model/model.onnx"));
        detector = new Detector(ModelLoader.ensure(cfg, store), cfg.threshold);
    }

    @AfterAll static void tearDown() {
        if (detector != null) detector.close();
        if (store != null) {
            System.out.println("cleanup removed " + store.deleteWritten() + " object version(s) written by this test run");
            store.close();
        }
    }

    private static Path frames(String... names) throws Exception {
        Path d = Files.createTempDirectory("frames");
        for (String n : names) Files.copy(Path.of("fixtures", n), d.resolve(n));
        return d;
    }

    private Worker worker() { return new Worker(cfg, store, detector, log); }

    @Test @Order(1) void modelWithAChangedShaIsRejectedBeforeLoading() throws Exception {
        Config bad = Config.of(Map.of("B2_APPLICATION_KEY_ID", cfg.keyId, "B2_APPLICATION_KEY", cfg.key, "B2_BUCKET_NAME", cfg.bucket,
            "B2_WORK_PREFIX", cfg.workPrefix, "B2_MODEL_SHA1", "0000000000000000000000000000000000000000"));
        CaptureException e = assertThrows(CaptureException.class, () -> ModelLoader.ensure(bad, store));
        assertEquals(CaptureException.MODEL, e.exitCode());
        assertTrue(e.getMessage().contains("mismatch"));
        assertFalse(e.getMessage().contains(cfg.key));
    }

    @Test @Order(2) void uploadOfTheWrongLocalModelIsRefused() throws Exception {
        Path other = Files.createTempFile("model", ".onnx");
        Files.writeString(other, "not the model");
        assertEquals(CaptureException.MODEL, assertThrows(CaptureException.class, () -> Producer.uploadModel(cfg, store, other)).exitCode());
    }

    @Test @Order(3) void manifestWaitsForEveryDescriptorFrameThenIsWrittenLast() throws Exception {
        String b = "complete";
        String prefix = cfg.batchPrefix(b);
        // Descriptor lists 3 frames; only 2 arrive first, out of order, and the descriptor is last.
        Path all = frames("bicycle.jpg", "dog-on-dirt-road.jpg", "car-park.jpg");
        List<Json.Entry> entries = new ArrayList<>();
        for (String n : List.of("bicycle.jpg", "dog-on-dirt-road.jpg", "car-park.jpg")) {
            entries.add(new Json.Entry(Worker.frameId(n), n, Sha1.of(Files.readAllBytes(all.resolve(n)))));
        }
        for (String n : List.of("dog-on-dirt-road.jpg", "bicycle.jpg")) store.upload(prefix + "frames/" + n, Files.readAllBytes(all.resolve(n)), "image/jpeg");
        store.upload(prefix + "descriptor.json", Json.write(new Json.Descriptor(b, entries)), "application/json");
        Worker w = worker();
        assertEquals(2, w.runPass());
        assertNull(store.infoOrNull(prefix + "manifest.json"), "no manifest while a descriptor frame is missing");
        store.upload(prefix + "frames/car-park.jpg", Files.readAllBytes(all.resolve("car-park.jpg")), "image/jpeg");
        assertEquals(1, w.runPass());
        B2FileVersion man = store.infoOrNull(prefix + "manifest.json");
        assertNotNull(man);
        for (String id : List.of("bicycle", "dog-on-dirt-road", "car-park")) {
            assertTrue(store.infoOrNull(prefix + "detections/" + id + ".json").getUploadTimestamp() <= man.getUploadTimestamp(), "manifest is written last");
        }
        // Manifest integrity: every checksum and identity matches what is stored.
        Json.Manifest m = Json.read(store.download(prefix + "manifest.json"), Json.Manifest.class);
        assertEquals(Config.PINNED_MODEL_SHA1, m.model().sha1());
        assertEquals(3, m.entries().size());
        for (Json.ManifestEntry e : m.entries()) {
            assertEquals(e.frameSha1(), Sha1.of(store.download(prefix + e.frame())));
            assertEquals(e.detectionsSha1(), Sha1.of(store.download(prefix + e.detections())));
        }
        Json.FrameResult dog = Json.read(store.download(prefix + "detections/dog-on-dirt-road.json"), Json.FrameResult.class);
        assertTrue(dog.detections().stream().anyMatch(d -> d.label().equals("dog")));
        assertEquals(Config.PINNED_MODEL_SHA1, dog.model().sha1());
        // Outputs and state are never inference inputs: another pass processes nothing.
        assertEquals(0, w.runPass());
    }

    @Test @Order(4) void anEmptyResultIsRecordedExplicitly() throws Exception {
        String b = "empty";
        Path d = Files.createTempDirectory("blank");
        Files.write(d.resolve("blank.png"), DetectorTest.blank());
        Producer.uploadBatch(cfg, store, b, d, log);
        assertEquals(1, worker().runPass());
        Json.FrameResult r = Json.read(store.download(cfg.batchPrefix(b) + "detections/blank.json"), Json.FrameResult.class);
        assertEquals(0, r.count());
        assertTrue(r.detections().isEmpty());
        assertNotNull(store.infoOrNull(cfg.batchPrefix(b) + "manifest.json"));
    }

    @Test @Order(5) void restartAfterOutputBeforeCheckpointDoesNotDuplicateResults() throws Exception {
        String b = "restart";
        Producer.uploadBatch(cfg, store, b, frames("bicycle.jpg", "dog-on-dirt-road.jpg"), log);
        Worker first = worker();
        first.setHook(name -> { throw new IllegalStateException("simulated crash after the output, before the state checkpoint"); });
        assertThrows(IllegalStateException.class, first::runPass);
        String firstOut = cfg.batchPrefix(b) + "detections/bicycle.json";
        B2FileVersion before = store.infoOrNull(firstOut);
        assertNotNull(before, "the output was durable before the crash");
        int mark = logBytes.size();
        assertEquals(1, worker().runPass(), "only the frame without an output is processed again");
        assertEquals(before.getFileId(), store.infoOrNull(firstOut).getFileId(), "the finished frame was not rewritten");
        assertFalse(logBytes.toString().substring(mark).contains("bicycle ->"));
        assertNotNull(store.infoOrNull(cfg.batchPrefix(b) + "manifest.json"));
    }

    @Test @Order(6) void aFrameThatDoesNotMatchTheDescriptorIsRejected() throws Exception {
        String b = "tampered";
        String prefix = cfg.batchPrefix(b);
        byte[] img = Files.readAllBytes(Path.of("fixtures/bicycle.jpg"));
        store.upload(prefix + "frames/bicycle.jpg", img, "image/jpeg");
        store.upload(prefix + "descriptor.json", Json.write(new Json.Descriptor(b, List.of(new Json.Entry("bicycle", "bicycle.jpg", "0".repeat(40))))), "application/json");
        CaptureException e = assertThrows(CaptureException.class, () -> worker().runPass());
        assertEquals(CaptureException.BATCH, e.exitCode());
        assertNull(store.infoOrNull(prefix + "manifest.json"));
    }

    @Test @Order(7) void aTokenForOneBatchReadsThatBatchOnlyAndExpires() throws Exception {
        assertEquals(CaptureException.BATCH, assertThrows(CaptureException.class, () -> Handoff.issue(cfg, store, "no-such-batch", 60)).exitCode(),
            "no grant for a batch without a manifest");
        Handoff.Grant g = Handoff.issue(cfg, store, "complete", 60);
        Consumer consumer = new Consumer();
        Path out = Files.createTempDirectory("consumed");
        assertEquals(3, consumer.fetch(g, out));
        assertTrue(Files.exists(out.resolve("detections/car-park.json")));
        // Another batch, the model object and the state object are outside the granted prefix.
        for (String other : List.of(cfg.batchPrefix("restart") + "manifest.json", cfg.modelObject(), cfg.statePath())) {
            CaptureException e = assertThrows(CaptureException.class, () -> consumer.getAbsolute(g, other), other);
            assertEquals(CaptureException.TOKEN, e.exitCode());
        }
        // An expired token is refused.
        Handoff.Grant shortLived = Handoff.issue(cfg, store, "complete", 1);
        Thread.sleep(3500);
        assertEquals(CaptureException.TOKEN, assertThrows(CaptureException.class, () -> consumer.get(shortLived, "manifest.json")).exitCode());
        // The grant holds no application key.
        assertFalse(new com.google.gson.Gson().toJson(g).contains(cfg.key));
        assertThrows(CaptureException.class, () -> Handoff.issue(cfg, store, "complete", Handoff.MAX_SECONDS + 1));
    }

    @Test @Order(8) void aBadBatchDoesNotStopTheServiceFromProcessingOthers() throws Exception {
        // "tampered" from the earlier test is still in the bucket and fails every strict pass.
        assertThrows(CaptureException.class, () -> worker().runPass());
        Producer.uploadBatch(cfg, store, "after-bad", frames("dog-on-dirt-road.jpg"), log);
        int mark = logBytes.size();
        assertEquals(1, worker().runTolerantPass());
        assertNotNull(store.infoOrNull(cfg.batchPrefix("after-bad") + "manifest.json"));
        assertTrue(logBytes.toString().substring(mark).contains("batch tampered skipped for now"));
    }

    @Test @Order(9) void aMalformedDescriptorSkipsTheBatchInsteadOfCrashingTheService() throws Exception {
        String prefix = cfg.batchPrefix("malformed");
        store.upload(prefix + "frames/bicycle.jpg", Files.readAllBytes(Path.of("fixtures/bicycle.jpg")), "image/jpeg");
        store.upload(prefix + "descriptor.json", "{\"batch\":\"malformed\"}".getBytes(), "application/json");
        int mark = logBytes.size();
        worker().runTolerantPass();   // must not throw
        assertTrue(logBytes.toString().substring(mark).contains("batch malformed skipped for now"));
        assertNull(store.infoOrNull(prefix + "manifest.json"));
    }

    @Test @Order(10) void aCorruptStateObjectIsTreatedAsEmpty() throws Exception {
        store.upload(cfg.statePath(), "garbage{".getBytes(), "application/json");
        int mark = logBytes.size();
        worker().runTolerantPass();   // rescans; finished results are not rewritten
        assertTrue(logBytes.toString().substring(mark).contains("state/worker.json is unreadable"));
    }

    @Test @Order(11) @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "B2_WEBHOOK_TESTS", matches = "1")
    void duplicateWebhookEventsAgainstTheSameWorkerDoNotRewriteResults() throws Exception {
        String b = "hooked";
        String prefix = cfg.batchPrefix(b);
        Worker w = worker();
        try (Webhook hook = new Webhook(0, WebhookTest.SECRET, w::hint, log)) {
            hook.start();
            Producer.uploadBatch(cfg, store, b, frames("dog-on-dirt-road.jpg"), log);
            String ev = WebhookTest.body("evt-1", prefix + "frames/dog-on-dirt-road.jpg");
            assertEquals(200, WebhookTest.post(hook, ev, WebhookTest.sign(ev, WebhookTest.SECRET)));
            assertEquals(200, WebhookTest.post(hook, ev, WebhookTest.sign(ev, WebhookTest.SECRET)), "duplicate delivery");
            String bad = ev.replace("dog-on", "cat-on");
            assertEquals(401, WebhookTest.post(hook, bad, WebhookTest.sign(ev, WebhookTest.SECRET)));
            assertEquals(1, w.hintedCount(), "one verified event, the duplicate and the tampered one add nothing");
            assertEquals(1, w.runTolerantPass());
            String det = prefix + "detections/dog-on-dirt-road.json";
            String id = store.infoOrNull(det).getFileId();
            assertEquals(200, WebhookTest.post(hook, ev, WebhookTest.sign(ev, WebhookTest.SECRET)));
            assertEquals(0, w.runTolerantPass());
            assertEquals(id, store.infoOrNull(det).getFileId(), "the result was not rewritten");
            assertNotNull(store.infoOrNull(prefix + "manifest.json"));
        }
    }
}
