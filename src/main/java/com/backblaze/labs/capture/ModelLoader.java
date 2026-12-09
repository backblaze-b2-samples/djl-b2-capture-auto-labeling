package com.backblaze.labs.capture;

import com.backblaze.b2.client.structures.B2FileVersion;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Fetches the model object from B2 and checks its SHA-1 against the pinned value before DJL ever loads it. */
public final class ModelLoader {
    private ModelLoader() {}

    /** Returns the directory holding a verified {@code model.onnx}. */
    public static Path ensure(Config config, B2Store store) throws CaptureException {
        B2FileVersion info = store.infoOrNull(config.modelObject());
        if (info == null) {
            throw new CaptureException(CaptureException.MODEL, "model object not found in B2; run `upload-model` first");
        }
        byte[] data = store.download(config.modelObject());
        String actual = Sha1.of(data);
        if (!actual.equals(config.modelSha1)) {
            throw new CaptureException(CaptureException.MODEL,
                "model SHA-1 mismatch: expected " + config.modelSha1 + " but the object in B2 hashes to " + actual + "; refusing to load it");
        }
        Path dir = config.cacheDir.resolve("model-" + actual);
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "model", ".part");
            Files.write(tmp, data);
            Files.move(tmp, dir.resolve("model.onnx"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new CaptureException(CaptureException.MODEL, "could not write the model cache under " + config.cacheDir, e);
        }
        return dir;
    }
}
