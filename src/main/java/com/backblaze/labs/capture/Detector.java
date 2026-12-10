package com.backblaze.labs.capture;

import ai.djl.inference.Predictor;
import ai.djl.ndarray.NDArray;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.NDManager;
import ai.djl.ndarray.types.Shape;
import ai.djl.repository.zoo.Criteria;
import ai.djl.repository.zoo.ZooModel;
import ai.djl.translate.NoopTranslator;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * RT-DETR (r18vd, Apache-2.0) object detector run through DJL on the ONNX Runtime CPU engine.
 * Preprocessing follows the model's preprocessor_config.json: resize to 640x640, scale by 1/255,
 * no mean/std normalization. Outputs are {@code logits [1,300,80]} and {@code pred_boxes [1,300,4]}
 * (normalized center x, center y, width, height).
 */
public final class Detector implements AutoCloseable {
    static final int SIZE = 640;
    static final long MAX_PIXELS = 50_000_000L;
    static final String[] LABELS = {
        "person", "bicycle", "car", "motorbike", "aeroplane", "bus", "train", "truck", "boat", "traffic light",
        "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
        "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
        "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard",
        "tennis racket", "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
        "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "sofa",
        "pottedplant", "bed", "diningtable", "toilet", "tvmonitor", "laptop", "mouse", "remote", "keyboard",
        "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase",
        "scissors", "teddy bear", "hair drier", "toothbrush"};

    private final ZooModel<NDList, NDList> model;
    private final Predictor<NDList, NDList> predictor;
    private final NDManager manager = NDManager.newBaseManager();
    private final double threshold;

    public Detector(Path modelDir, double threshold) throws Exception {
        this.threshold = threshold;
        Criteria<NDList, NDList> criteria = Criteria.builder().setTypes(NDList.class, NDList.class)
            .optModelPath(modelDir).optModelName("model").optEngine("OnnxRuntime")
            .optTranslator(new NoopTranslator()).build();
        this.model = criteria.loadModel();
        this.predictor = model.newPredictor();
    }

    public synchronized List<Detection> detect(byte[] imageBytes) throws Exception {
        try (javax.imageio.stream.ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(imageBytes))) {
            java.util.Iterator<javax.imageio.ImageReader> readers = iis == null ? java.util.Collections.emptyIterator() : ImageIO.getImageReaders(iis);
            if (readers.hasNext()) {
                javax.imageio.ImageReader r = readers.next();
                try {
                    r.setInput(iis);
                    if ((long) r.getWidth(0) * r.getHeight(0) > MAX_PIXELS) throw new IOException("frame is larger than " + MAX_PIXELS / 1_000_000 + " megapixels");
                } finally { r.dispose(); }
            }
        }
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(imageBytes));
        if (img == null) throw new IOException("frame is not a decodable image");
        int w = img.getWidth();
        int h = img.getHeight();
        BufferedImage scaled = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, SIZE, SIZE, null);
        g.dispose();
        float[] chw = new float[3 * SIZE * SIZE];
        for (int yy = 0; yy < SIZE; yy++) {
            for (int xx = 0; xx < SIZE; xx++) {
                int rgb = scaled.getRGB(xx, yy);
                int i = yy * SIZE + xx;
                chw[i] = ((rgb >> 16) & 0xFF) / 255f;
                chw[SIZE * SIZE + i] = ((rgb >> 8) & 0xFF) / 255f;
                chw[2 * SIZE * SIZE + i] = (rgb & 0xFF) / 255f;
            }
        }
        try (NDManager sub = manager.newSubManager()) {
            NDArray x = sub.create(chw, new Shape(1, 3, SIZE, SIZE));
            x.setName("pixel_values");
            NDList out = predictor.predict(new NDList(x));
            float[] logits = out.get(0).toFloatArray();
            float[] boxes = out.get(1).toFloatArray();
            int labels = LABELS.length;
            int queries = logits.length / labels;
            List<Detection> found = new ArrayList<>();
            for (int q = 0; q < queries; q++) {
                int best = 0;
                float bestLogit = Float.NEGATIVE_INFINITY;
                for (int c = 0; c < labels; c++) {
                    float v = logits[q * labels + c];
                    if (v > bestLogit) { bestLogit = v; best = c; }
                }
                double score = 1.0 / (1.0 + Math.exp(-bestLogit));
                if (score < threshold) continue;
                double cx = boxes[q * 4], cy = boxes[q * 4 + 1], bw = boxes[q * 4 + 2], bh = boxes[q * 4 + 3];
                double x0 = Math.max(0, (cx - bw / 2) * w), y0 = Math.max(0, (cy - bh / 2) * h);
                double x1 = Math.min(w, (cx + bw / 2) * w), y1 = Math.min(h, (cy + bh / 2) * h);
                found.add(new Detection(LABELS[best], best, round(score), round(x0), round(y0), round(x1 - x0), round(y1 - y0)));
            }
            found.sort((a, b) -> Double.compare(b.confidence(), a.confidence()));
            return found;
        }
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }

    @Override public void close() {
        predictor.close();
        model.close();
        manager.close();
    }
}
