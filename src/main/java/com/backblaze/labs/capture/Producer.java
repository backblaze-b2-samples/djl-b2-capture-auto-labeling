package com.backblaze.labs.capture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/** Plays the capture producer: uploads frames (any order) and the batch descriptor last. */
public final class Producer {
    private Producer() {}

    public static void uploadModel(Config config, B2Store store, Path file) throws CaptureException {
        byte[] data = read(file);
        String sha1 = Sha1.of(data);
        if (!sha1.equals(config.modelSha1)) {
            throw new CaptureException(CaptureException.MODEL, "local model hashes to " + sha1 + ", not the pinned " + config.modelSha1 + "; not uploading");
        }
        store.upload(config.modelObject(), data, "application/octet-stream");
    }

    /** Uploads every image in {@code dir} under the batch (reversed order, to exercise out-of-order arrival), then the descriptor. */
    public static int uploadBatch(Config config, B2Store store, String batchId, Path dir, java.io.PrintStream log) throws CaptureException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().matches("(?i).+\\.(jpe?g|png)")).sorted().forEach(files::add);
        } catch (IOException e) {
            throw new CaptureException(CaptureException.CONFIG, "cannot read " + dir, e);
        }
        if (files.isEmpty()) throw new CaptureException(CaptureException.CONFIG, "no .jpg or .png frames in " + dir);
        List<Json.Entry> entries = new ArrayList<>();
        for (Path p : files) {
            byte[] data = read(p);
            String name = p.getFileName().toString();
            entries.add(new Json.Entry(Worker.frameId(name), name, Sha1.of(data)));
        }
        List<Path> order = new ArrayList<>(files);
        Collections.reverse(order);
        int i = 0;
        for (Path p : order) {
            store.upload(config.batchPrefix(batchId) + "frames/" + p.getFileName(), read(p),
                p.getFileName().toString().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg");
            log.printf("uploaded frame %d/%d%n", ++i, order.size());
        }
        store.upload(config.batchPrefix(batchId) + "descriptor.json", Json.write(new Json.Descriptor(batchId, entries)), "application/json");
        log.println("uploaded descriptor (batch sealed)");
        return files.size();
    }

    private static byte[] read(Path p) throws CaptureException {
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            throw new CaptureException(CaptureException.CONFIG, "cannot read " + p, e);
        }
    }
}
