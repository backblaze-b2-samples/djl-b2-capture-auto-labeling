package com.backblaze.labs.capture;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** The annotate command draws the real detector's boxes on the real fixture; no B2 needed. */
class AnnotatorTest {
    @Test void drawsTheDetectedBoxOnTheFrame() throws Exception {
        byte[] jpg = Files.readAllBytes(Path.of("fixtures/dog-on-dirt-road.jpg"));
        List<Detection> found;
        try (Detector d = new Detector(Path.of(".local/model"), 0.5)) { found = d.detect(jpg); }
        assertFalse(found.isEmpty());
        Path dir = Files.createTempDirectory("results");
        Files.createDirectories(dir.resolve("frames"));
        Files.createDirectories(dir.resolve("detections"));
        Files.write(dir.resolve("frames/dog.jpg"), jpg);
        Json.FrameResult fr = new Json.FrameResult("b", "dog", new Json.Source("frames/dog.jpg", Sha1.of(jpg)),
            new Json.Model("m", Config.PINNED_MODEL_SHA1), found.size(), found);
        Files.write(dir.resolve("detections/dog.json"), Json.write(fr));
        Files.write(dir.resolve("manifest.json"), Json.write(new Json.Manifest("b", fr.model(), "x",
            List.of(new Json.ManifestEntry("dog", "frames/dog.jpg", Sha1.of(jpg), "detections/dog.json", "y", found.size())))));
        Path out = dir.resolve("annotated");
        assertEquals(1, Annotator.run(dir, out, new java.io.PrintStream(new ByteArrayOutputStream())));
        BufferedImage before = ImageIO.read(dir.resolve("frames/dog.jpg").toFile());
        BufferedImage after = ImageIO.read(out.resolve("dog.png").toFile());
        assertEquals(before.getWidth(), after.getWidth());
        assertEquals(before.getHeight(), after.getHeight());
        Detection d = found.get(0);
        int x = (int) Math.round(d.x()), y = (int) Math.round(d.y() + d.height() / 2);
        assertNotEquals(before.getRGB(x, y) & 0xFFFFFF, after.getRGB(x, y) & 0xFFFFFF, "the box edge is drawn");
        assertEquals(before.getRGB(5, 5) & 0xFFFFFF, after.getRGB(5, 5) & 0xFFFFFF, "pixels away from boxes are untouched");
    }

    @Test void refusesADirectoryWithoutAManifest() {
        CaptureException e = assertThrows(CaptureException.class, () -> Annotator.run(Path.of("src"), Path.of("build/x"), System.out));
        assertEquals(CaptureException.CONFIG, e.exitCode());
    }
}
