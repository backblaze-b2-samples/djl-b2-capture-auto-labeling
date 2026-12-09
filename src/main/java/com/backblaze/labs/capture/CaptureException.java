package com.backblaze.labs.capture;

/** An error the CLI can show as one short, secret-free line. {@code exitCode} tells callers the kind apart. */
public class CaptureException extends Exception {
    public static final int CONFIG = 2;
    public static final int MODEL = 3;
    public static final int B2 = 4;
    public static final int BATCH = 5;
    public static final int TOKEN = 6;

    private final int exitCode;

    public CaptureException(int exitCode, String message) { super(message); this.exitCode = exitCode; }

    public CaptureException(int exitCode, String message, Throwable cause) { super(message, cause); this.exitCode = exitCode; }

    public int exitCode() { return exitCode; }
}
