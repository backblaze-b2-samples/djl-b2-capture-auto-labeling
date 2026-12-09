package com.backblaze.labs.capture;

/** One detected object. Box coordinates are pixels of the source image: x, y, width, height. */
public record Detection(String label, int classId, double confidence, double x, double y, double width, double height) {}
