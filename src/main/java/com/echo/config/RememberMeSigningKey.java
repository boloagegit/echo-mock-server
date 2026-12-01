package com.echo.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** Persistent installation-specific key for deployments that have not supplied a secret. */
final class RememberMeSigningKey {
    private static final Set<String> PLACEHOLDERS = Set.of(
            "change-me-in-production",
            "echo-remember-me-secret");

    private RememberMeSigningKey() { }

    static String resolve(String configured, Path file) throws IOException {
        return PersistentSecretKey.resolve(configured, file, "remember-me", PLACEHOLDERS);
    }
}
