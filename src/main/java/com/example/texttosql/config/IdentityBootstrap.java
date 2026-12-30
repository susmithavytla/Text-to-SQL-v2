package com.example.texttosql.config;

import com.example.texttosql.repository.IdentityStore;
import com.example.texttosql.security.LoginPasswords;
import com.example.texttosql.security.UserScope;
import com.example.texttosql.service.AccountService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Locale;

/** The administrator and optional packaged examples are inserted in one first-run transaction. */
@Component
final class IdentityBootstrap {
    IdentityBootstrap(
            IdentityStore store,
            AccountService accounts,
            LoginPasswords passwords,
            JsonMapper json,
            Environment env,
            @Value("${app.admin-password}") String initial,
            @Value("${app.auth-seed-demo}") boolean seedDemo) {
        store.initialize(
                () -> {
                    if (!LoginPasswords.valid(initial))
                        throw new IllegalStateException(
                                "First start requires ADMIN_PASSWORD (12 characters minimum, 72"
                                        + " UTF-8 bytes maximum).");
                    return passwords.encode(initial);
                },
                () -> {
                    if (!seedDemo) return;
                    try (var in = new ClassPathResource("demo-users.json").getInputStream()) {
                        for (var sample : json.readValue(in, UserScope[].class)) {
                            // Only the packaged examples can name seed variables. No uploaded file
                            // is consulted.
                            String name = sample.username();
                            String password = env.getProperty("app.users." + name);
                            if (password == null)
                                password =
                                        env.getProperty(
                                                name.toUpperCase(Locale.ROOT) + "_PASSWORD", "");
                            if (!password.isBlank()) accounts.create(sample, password);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("Cannot read packaged demo logins.");
                    }
                });
    }
}
