package com.example.texttosql.config;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.security.LoginPasswords;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class LoginPasswordsTest {
    @Test
    void rejectsBlankShortMalformedAndTruncatedCredentials() {
        assertFalse(LoginPasswords.valid(null));
        assertFalse(LoginPasswords.valid(" ".repeat(12)));
        assertFalse(LoginPasswords.valid("a".repeat(11)));
        assertFalse(LoginPasswords.valid("a".repeat(12) + "\0"));
        assertFalse(LoginPasswords.valid("😀".repeat(6)));
        assertFalse(LoginPasswords.valid("a".repeat(12) + '\ud800'));
        assertTrue(LoginPasswords.valid("é".repeat(36)));
        assertFalse(LoginPasswords.valid("é".repeat(37)));
    }

    @Test
    void eachPasswordIsSaltedAndAnOverlengthSuffixCannotAuthenticate() {
        var encoder = new LoginPasswords();
        String secret = UUID.randomUUID().toString().repeat(2);
        String hash = encoder.encode(secret);
        assertNotEquals(secret, hash);
        assertNotEquals(encoder.encode(secret), hash);
        assertTrue(encoder.matches(secret, hash));
        assertFalse(encoder.matches(secret + "!", hash));
    }
}
