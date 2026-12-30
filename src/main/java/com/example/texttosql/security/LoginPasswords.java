package com.example.texttosql.security;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/** Check UTF-8 length before BCrypt, including on login. Never accept a truncated password. */
@Component
public final class LoginPasswords implements PasswordEncoder {
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public static boolean valid(String value) {
        return value != null
                && value.length() <= 72
                && !value.isBlank()
                && value.codePointCount(0, value.length()) >= 12
                && value.indexOf('\0') < 0
                && StandardCharsets.UTF_8.newEncoder().canEncode(value)
                && value.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    @Override
    public String encode(CharSequence value) {
        // Spring also encodes a sentinel when mitigating unknown-user timing.
        return bcrypt.encode(value);
    }

    @Override
    public boolean matches(CharSequence value, String encoded) {
        return value != null && valid(value.toString()) && bcrypt.matches(value, encoded);
    }
}
