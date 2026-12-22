package com.echo.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** Persistent installation-specific key for deployments that have not supplied a secret. */
final class RememberMeSigningKey {
    private static final Set<String> PLACEHOLDERS = Set.of(
            "change-me-in-production",
            "echo-remember-me-secret");
    /** Former docker-compose.yml default. Still honored so that existing deployments keep working, but public. */
    static final String FORMER_COMPOSE_DEFAULT = "change-me";
    private static final Logger LOG = LoggerFactory.getLogger(RememberMeSigningKey.class);

    private RememberMeSigningKey() { }

    static String resolve(String configured, Path file) throws IOException {
        if (FORMER_COMPOSE_DEFAULT.equals(configured)) {
            LOG.warn("ECHO_REMEMBER_ME_KEY is the public example value '{}'. Remove it to use a generated "
                    + "installation key, or set a private value; users then sign in once more.", FORMER_COMPOSE_DEFAULT);
        }
        return PersistentSecretKey.resolve(configured, file, "remember-me", PLACEHOLDERS);
    }
}
