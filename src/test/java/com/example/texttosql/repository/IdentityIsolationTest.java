package com.example.texttosql.repository;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** Exercise the PostgreSQL grants, policies and trigger independently of the Java login checks. */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "TEST_DB_PASSWORD", matches = ".+")
@EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
@EnabledIfEnvironmentVariable(named = "AUTH_DB_PASSWORD", matches = ".+")
class IdentityIsolationTest {
    private static final String INSERT =
            """
            INSERT INTO identity_store.accounts
                (username, password_hash, role, domain_id, tenant_id, subject_id, unit_id)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String HASH =
            new BCryptPasswordEncoder(10).encode(UUID.randomUUID().toString());
    private final String login =
            "test" + UUID.randomUUID().toString().replace("-", "").substring(0, 22);
    private Connection identity;

    @BeforeEach
    void openTransaction() throws SQLException {
        identity = connect("identity_service", "AUTH_DB_PASSWORD");
        identity.setAutoCommit(false);
    }

    @AfterEach
    void discardTestLogins() throws SQLException {
        if (identity != null) {
            try (var connection = identity) {
                connection.rollback();
            }
        }
    }

    @Test
    void credentialsAndBusinessDataAreAccessibleOnlyToTheirOwnServices() throws SQLException {
        try (var reader = connect("question_reader", "QUERY_DB_PASSWORD");
                var publisher = connect("catalog_publisher", "TEST_DB_PASSWORD")) {
            for (var other : new Connection[] {reader, publisher}) {
                try (var statement = other.createStatement()) {
                    for (var table : new String[] {"accounts", "scope_targets"}) {
                        var sql = "SELECT * FROM identity_store." + table + " LIMIT 0";
                        assertEquals(
                                "42501",
                                assertThrows(SQLException.class, () -> statement.execute(sql))
                                        .getSQLState());
                    }
                }
            }
        }
        denied("42501", "SELECT * FROM banking.customers LIMIT 0");
        denied("42501", "SELECT * FROM platform.active_catalogs LIMIT 0");
        denied("42501", "SELECT * FROM bank_auth.app_users LIMIT 0");
    }

    @Test
    void onlyBoundedBcryptHashesCanBeStored() throws SQLException {
        for (var invalid :
                new String[] {
                    "plaintext",
                    HASH.substring(1),
                    HASH.replace("$10$", "$09$"),
                    HASH.replace("$10$", "$15$")
                }) {
            denied("23514", INSERT, login, invalid, "CUSTOMER", "banking", 1, 101, null);
        }
        assertEquals(1, update(INSERT, login, HASH, "CUSTOMER", "banking", 1, 101, null));
        denied(
                "23514",
                "UPDATE identity_store.accounts SET password_hash = ? WHERE username = ?",
                "plaintext",
                login);
    }

    @Test
    void scopeMustMatchTheDomainRoleTenantAndSubjectOrUnit() throws SQLException {
        // Customer 102 and branch 20 exist only in bank 1.
        denied("23514", INSERT, login, HASH, "CUSTOMER", "banking", 2, 102, null);
        denied("23514", INSERT, login, HASH, "EMPLOYEE", "banking", 2, null, 20);
        denied("23514", INSERT, login, HASH, "CUSTOMER", "banking", 1, 101, 10);
        denied("23514", INSERT, login, HASH, "EMPLOYEE", "banking", 1, 101, null);
        denied("23514", INSERT, login, HASH, "CUSTOMER", "travel", 7, 11, null);
        assertEquals(1, update(INSERT, login, HASH, "TRAVELER", "travel", 7, 11, null));
    }

    @Test
    void serviceCannotChangeAdministratorOrGrantNewPrivileges() throws SQLException {
        update(
                INSERT + " ON CONFLICT (username) DO NOTHING",
                "admin",
                HASH,
                "ADMIN",
                null,
                null,
                null,
                null);
        var initial = revision("admin");
        assertEquals(
                0,
                update(
                        "UPDATE identity_store.accounts SET enabled = false WHERE username ="
                                + " 'admin'"));
        assertEquals(
                0,
                update(
                        "UPDATE identity_store.accounts SET password_hash = ? WHERE username ="
                                + " 'admin'",
                        HASH));
        assertEquals(initial, revision("admin"));
        denied("23514", INSERT, login, HASH, "ADMIN", null, null, null, null);
        assertEquals(1, update(INSERT, login, HASH, "LIBRARIAN", "library", 9, null, 31));
        denied(
                "42501",
                "UPDATE identity_store.accounts SET role = 'ADMIN' WHERE username = ?",
                login);
        denied(
                "42501",
                "UPDATE identity_store.accounts SET unit_id = 32 WHERE username = ?",
                login);
        denied(
                "42501",
                "UPDATE identity_store.accounts SET revision = gen_random_uuid() WHERE username ="
                        + " ?",
                login);
        denied("42501", "DELETE FROM identity_store.accounts WHERE username = ?", login);
    }

    @Test
    void disablingReenablingAndResettingPasswordsEachRotateTheRevision() throws SQLException {
        assertEquals(1, update(INSERT, login, HASH, "CUSTOMER", "banking", 1, 101, null));
        var initial = revision(login);
        assertEquals(
                1,
                update(
                        "UPDATE identity_store.accounts SET enabled = false WHERE username = ?",
                        login));
        var disabled = revision(login);
        assertNotEquals(initial, disabled);
        assertEquals(
                1,
                update(
                        "UPDATE identity_store.accounts SET enabled = true WHERE username = ?",
                        login));
        var restored = revision(login);
        assertNotEquals(disabled, restored);
        assertNotEquals(initial, restored);
        var replacement = new BCryptPasswordEncoder().encode(UUID.randomUUID().toString());
        assertEquals(
                1,
                update(
                        "UPDATE identity_store.accounts SET password_hash = ? WHERE username = ?",
                        replacement,
                        login));
        assertNotEquals(restored, revision(login));
    }

    private static Connection connect(String role, String key) throws SQLException {
        return DriverManager.getConnection(System.getenv("TEST_DB_URL"), role, System.getenv(key));
    }

    private UUID revision(String username) throws SQLException {
        try (var statement =
                identity.prepareStatement(
                        "SELECT revision FROM identity_store.accounts WHERE username = ?")) {
            statement.setString(1, username);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getObject(1, UUID.class);
            }
        }
    }

    private int update(String sql, Object... parameters) throws SQLException {
        try (var statement = identity.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) statement.setObject(i + 1, parameters[i]);
            return statement.executeUpdate();
        }
    }

    private void denied(String state, String sql, Object... parameters) throws SQLException {
        // A rejected statement aborts the PostgreSQL transaction until rollback.
        var savepoint = identity.setSavepoint();
        try {
            assertEquals(
                    state,
                    assertThrows(SQLException.class, () -> update(sql, parameters)).getSQLState());
        } finally {
            identity.rollback(savepoint);
            identity.releaseSavepoint(savepoint);
        }
    }
}
