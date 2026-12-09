package com.backblaze.labs.capture;
import java.nio.file.*;
public class Spike {
    public static void main(String[] a) throws Exception {
        try (Detector d = new Detector(Path.of(a[0]), 0.5)) {
            for (int i = 1; i < a.length; i++) {
                System.out.println(a[i]);
                for (Detection x : d.detect(Files.readAllBytes(Path.of(a[i])))) System.out.println("  " + x);
            }
        }
    }
}
