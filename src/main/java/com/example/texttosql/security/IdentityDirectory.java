package com.example.texttosql.security;

import java.util.Optional;

/** Authentication only needs credential lookup and session checks. It cannot manage accounts. */
public interface IdentityDirectory {
    record Login(UserScope scope, String hash) {
        @Override
        public String toString() {
            return "Login[redacted]";
        }
    }

    Optional<Login> findEnabled(String username);

    boolean current(UserScope scope);
}
