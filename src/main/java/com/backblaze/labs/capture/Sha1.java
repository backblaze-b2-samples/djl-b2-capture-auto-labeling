package com.backblaze.labs.capture;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class Sha1 {
    private Sha1() {}

    static String of(byte[] data) { return hex("SHA-1", data); }

    static String sha256(byte[] data) { return hex("SHA-256", data); }

    private static String hex(String alg, byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(alg).digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
