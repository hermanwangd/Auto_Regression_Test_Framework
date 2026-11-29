package com.specdriven.regression.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;

/** Matches the root handle used by the runner, independently of its implementation. */
public final class SecureDirectorySupport {
    public static final String CONDITION =
            "com.specdriven.regression.testsupport.SecureDirectorySupport#available";

    public static boolean available() throws IOException {
        Path root = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().getRoot();
        try (var directory = Files.newDirectoryStream(root)) {
            boolean supported = directory instanceof SecureDirectoryStream<?>;
            if (!supported && Boolean.parseBoolean(System.getenv("REQUIRE_RUNNER_SECURE_DIRECTORIES"))) {
                throw new IllegalStateException("This verification job requires SecureDirectoryStream");
            }
            return supported;
        }
    }

    private SecureDirectorySupport() {}
}
