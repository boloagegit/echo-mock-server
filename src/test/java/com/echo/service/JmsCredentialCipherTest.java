package com.echo.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JmsCredentialCipherTest {

    @TempDir
    Path tempDir;

    @Test
    void encryptsWithRandomIvAndDecryptsWithoutExposingPlaintext() {
        Path keyFile = tempDir.resolve("unused/jms-credential.key");
        var environment = new MockEnvironment()
                .withProperty("echo.jms.credential-key", "test-key-123")
                .withProperty("echo.jms.credential-key-file", keyFile.toString());
        var cipher = new JmsCredentialCipher(environment);

        String first = cipher.encrypt("密碼-secret");
        String second = cipher.encrypt("密碼-secret");

        assertThat(first).startsWith("v1:").doesNotContain("secret");
        assertThat(second).isNotEqualTo(first);
        assertThat(cipher.decrypt(first)).isEqualTo("密碼-secret");
        assertThat(cipher.decrypt(second)).isEqualTo("密碼-secret");
        assertThat(Files.exists(keyFile)).isFalse();
    }

    @Test
    void rejectsCiphertextEncryptedWithAnotherKey() {
        var first = new JmsCredentialCipher(
                new MockEnvironment().withProperty("echo.jms.credential-key", "first-key"));
        var second = new JmsCredentialCipher(
                new MockEnvironment().withProperty("echo.jms.credential-key", "second-key"));

        assertThatThrownBy(() -> second.decrypt(first.encrypt("secret")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ECHO_JMS_CREDENTIAL_KEY");
    }

    @Test
    void generatesPersistentKeyFileWhenUnconfiguredAndReusesAcrossRestarts() {
        Path keyFile = tempDir.resolve("data/jms-credential.key");
        var firstEnv = new MockEnvironment()
                .withProperty("echo.jms.credential-key", "")
                .withProperty("echo.jms.credential-key-file", keyFile.toString());
        var firstCipher = new JmsCredentialCipher(firstEnv);
        String encrypted = firstCipher.encrypt("broker-password");

        assertThat(Files.exists(keyFile)).isTrue();

        var restartedEnv = new MockEnvironment()
                .withProperty("echo.jms.credential-key-file", keyFile.toString());
        var restartedCipher = new JmsCredentialCipher(restartedEnv);

        assertThat(restartedCipher.decrypt(encrypted)).isEqualTo("broker-password");
    }

    @Test
    void ignoresRememberMeKeyAndPlaceholderCredentialKey() {
        Path keyFile = tempDir.resolve("data/jms-credential.key");
        var firstCipher = new JmsCredentialCipher(new MockEnvironment()
                .withProperty("echo.jms.credential-key", "change-me-in-production")
                .withProperty("echo.jms.credential-key-file", keyFile.toString())
                .withProperty("echo.remember-me.key", "remember-me-key-A"));
        String encrypted = firstCipher.encrypt("broker-password");

        var secondCipher = new JmsCredentialCipher(new MockEnvironment()
                .withProperty("echo.jms.credential-key", "")
                .withProperty("echo.jms.credential-key-file", keyFile.toString())
                .withProperty("echo.remember-me.key", "remember-me-key-B"));

        assertThat(secondCipher.decrypt(encrypted)).isEqualTo("broker-password");
    }

    @Test
    void failsFastWhenKeyFileIsCorrupt() throws Exception {
        Path keyFile = tempDir.resolve("data/jms-credential.key");
        Files.createDirectories(keyFile.getParent());
        Files.writeString(keyFile, "corrupt-key");

        var env = new MockEnvironment()
                .withProperty("echo.jms.credential-key", "")
                .withProperty("echo.jms.credential-key-file", keyFile.toString());

        assertThatThrownBy(() -> new JmsCredentialCipher(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to load or generate JMS credential key file");
    }
}
