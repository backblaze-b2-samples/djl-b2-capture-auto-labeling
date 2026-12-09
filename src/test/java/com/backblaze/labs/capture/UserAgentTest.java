package com.backblaze.labs.capture;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The B2 client is created in exactly one place; this fails if it ever loses the sample's user agent. */
class UserAgentTest {
    @Test void everyClientCarriesTheSampleUserAgent() throws Exception {
        assertEquals("b2ai-djl-capture-auto-labeling", Config.USER_AGENT);
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                String src = Files.readString(p);
                if (src.contains("B2StorageClientFactory")) {
                    assertTrue(src.contains(".create(config.keyId, config.key, Config.USER_AGENT)"), p + " creates a client without the user agent");
                }
            }
        }
        assertTrue(Files.readString(Path.of("src/main/java/com/backblaze/labs/capture/Consumer.java")).contains("\"User-Agent\", Config.USER_AGENT"));
    }
}
