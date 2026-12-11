package com.backblaze.labs.capture;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/**
 * Draws each detection's box and label on its frame, for a person to check the results by eye.
 * Reads a batch the consumer downloaded (manifest.json, frames/, detections/) and writes one PNG per frame.
 * Never touches B2.
 */
public final class Annotator {
    private static final Color[] PALETTE = {
        new Color(0xE6194B), new Color(0x3CB44B), new Color(0x4363D8), new Color(0xF58231), new Color(0x911EB4),
        new Color(0x008080), new Color(0xF032E6), new Color(0x9A6324)};

    private Annotator() {}

    /** Returns how many annotated images were written. */
    public static int run(Path resultsDir, Path outDir, java.io.PrintStream out) throws CaptureException {
        Path manifestFile = resultsDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestFile)) {
            throw new CaptureException(CaptureException.CONFIG, "no manifest.json in " + resultsDir + "; run `make demo` or `consume` first");
        }
        try {
            Json.Manifest m = Json.read(Files.readAllBytes(manifestFile), Json.Manifest.class);
            Files.createDirectories(outDir);
            int n = 0;
            for (Json.ManifestEntry e : m.entries()) {
                BufferedImage src = ImageIO.read(resultsDir.resolve(e.frame()).toFile());
                if (src == null) throw new CaptureException(CaptureException.BATCH, "frame " + e.frameId() + " is not a readable image");
                Json.FrameResult r = Json.read(Files.readAllBytes(resultsDir.resolve(e.detections())), Json.FrameResult.class);
                BufferedImage img = draw(src, r.detections());
                Path target = outDir.resolve(e.frameId() + ".png");
                ImageIO.write(img, "png", target.toFile());
                out.printf("%s: %d box(es) -> %s%n", e.frameId(), r.detections().size(), target);
                n++;
            }
            return n;
        } catch (IOException ex) {
            throw new CaptureException(CaptureException.CONFIG, "cannot read or write images: " + ex.getMessage(), ex);
        }
    }

    static BufferedImage draw(BufferedImage src, java.util.List<Detection> detections) {
        BufferedImage img = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(src, 0, 0, null);
        g.setStroke(new BasicStroke(Math.max(2f, src.getWidth() / 320f)));
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(12, src.getWidth() / 60)));
        FontMetrics fm = g.getFontMetrics();
        for (Detection d : detections) {
            Color c = PALETTE[d.classId() % PALETTE.length];
            int x = (int) Math.round(d.x()), y = (int) Math.round(d.y());
            int w = (int) Math.round(d.width()), h = (int) Math.round(d.height());
            g.setColor(c);
            g.drawRect(x, y, w, h);
            String label = String.format("%s %.2f", d.label(), d.confidence());
            int tw = fm.stringWidth(label) + 8, th = fm.getHeight();
            int ty = y - th >= 0 ? y - th : y;
            g.fillRect(x, ty, tw, th);
            g.setColor(Color.WHITE);
            g.drawString(label, x + 4, ty + fm.getAscent());
        }
        g.dispose();
        return img;
    }
}
