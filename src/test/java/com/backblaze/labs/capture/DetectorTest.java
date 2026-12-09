package com.backblaze.labs.capture;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real DJL + ONNX Runtime CPU inference on the CC0 fixtures. No B2 needed; run `make setup` first. */
class DetectorTest {
    static Detector detector;

    @BeforeAll static void load() throws Exception { detector = new Detector(Path.of(".local/model"), 0.5); }

    @AfterAll static void close() { detector.close(); }

    private static List<Detection> detect(String f) throws Exception { return detector.detect(Files.readAllBytes(Path.of("fixtures", f))); }

    @Test void findsABicycleAndAPerson() throws Exception {
        List<Detection> d = detect("bicycle.jpg");
        assertTrue(d.stream().anyMatch(x -> x.label().equals("bicycle") && x.confidence() > 0.8));
        assertTrue(d.stream().anyMatch(x -> x.label().equals("person")));
    }

    @Test void findsADog() throws Exception {
        List<Detection> d = detect("dog-on-dirt-road.jpg");
        assertTrue(d.stream().anyMatch(x -> x.label().equals("dog") && x.confidence() > 0.8));
    }

    @Test void findsSeveralCars() throws Exception {
        assertTrue(detect("car-park.jpg").stream().filter(x -> x.label().equals("car")).count() >= 5);
    }

    @Test void boxesStayInsideTheImage() throws Exception {
        for (Detection x : detect("car-park.jpg")) {
            assertTrue(x.x() >= 0 && x.y() >= 0 && x.x() + x.width() <= 960.5 && x.y() + x.height() <= 720.5, x.toString());
        }
    }

    @Test void aBlankImageHasNoDetections() throws Exception {
        assertTrue(detector.detect(blank()).isEmpty());
    }

    @Test void rejectsBytesThatAreNotAnImage() {
        assertThrows(java.io.IOException.class, () -> detector.detect("not an image".getBytes()));
    }

    static byte[] blank() throws Exception {
        BufferedImage img = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(128, 128, 128));
        g.fillRect(0, 0, 640, 480);
        g.dispose();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ImageIO.write(img, "png", o);
        return o.toByteArray();
    }
}
