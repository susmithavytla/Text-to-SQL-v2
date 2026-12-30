package com.example.texttosql;

import org.springframework.test.context.DynamicPropertyRegistry;

import java.util.UUID;

/** All application contexts in a test run share one disposable identity database. */
public final class DatabaseLogins {
    private DatabaseLogins() {}

    public static final String PASSWORD =
            System.getenv().getOrDefault("TEST_LOGIN_PASSWORD", UUID.randomUUID().toString());

    public static void configure(DynamicPropertyRegistry r) {
        r.add("app.admin-password", () -> PASSWORD);
        r.add("app.auth-seed-demo", () -> "true");
        for (String name :
                java.util.List.of(
                        "customer", "customer2", "employee", "employee2", "traveler", "librarian"))
            r.add("app.users." + name, () -> PASSWORD);
        r.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv("TEST_DB_USER"));
        r.add("spring.datasource.password", () -> System.getenv("TEST_DB_PASSWORD"));
    }
}
