package com.example.texttosql.repository;

import com.example.texttosql.security.IdentityDirectory;
import com.example.texttosql.security.UserScope;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/** Only this private pool can read credentials. Neither reporting SQL nor the publisher uses it. */
@Repository
public class IdentityStore implements IdentityDirectory {
    private static final String ACTIVE =
            """
FROM identity_store.accounts a
WHERE a.username = ? AND a.enabled AND (
    a.role = 'ADMIN' OR EXISTS (
        SELECT FROM identity_store.scope_targets t
         WHERE t.domain_id = a.domain_id AND t.role = a.role AND t.tenant_id = a.tenant_id
           AND t.subject_id IS NOT DISTINCT FROM a.subject_id
           AND t.unit_id IS NOT DISTINCT FROM a.unit_id))
""";
    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public IdentityStore(
            @Value("${spring.datasource.url}") String url,
            @Value("${app.auth-db-password}") String password) {
        if (password.isBlank()) throw new IllegalStateException("Set AUTH_DB_PASSWORD.");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("identity_service");
        config.setPassword(password);
        config.setPoolName("identity-pool");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.addDataSourceProperty("connectTimeout", 3);
        config.addDataSourceProperty("socketTimeout", 5);
        pool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(pool);
        jdbc.setQueryTimeout(3);
        tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    @PreDestroy
    void close() {
        pool.close();
    }

    @Override
    public Optional<Login> findEnabled(String username) {
        return jdbc
                .query(
                        """
SELECT a.username, a.role, a.tenant_id, a.subject_id, a.unit_id, a.domain_id,
       a.revision, a.password_hash
"""
                                + ACTIVE,
                        (rs, i) ->
                                new Login(
                                        new UserScope(
                                                rs.getString(1),
                                                rs.getString(2),
                                                rs.getLong(3),
                                                rs.getObject(4, Long.class),
                                                rs.getObject(5, Long.class),
                                                rs.getString(6),
                                                rs.getObject(7, UUID.class)),
                                        rs.getString(8)),
                        username)
                .stream()
                .findFirst();
    }

    /** Revalidate a session without retrieving a password hash. */
    @Override
    public boolean current(UserScope scope) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 " + ACTIVE + " AND a.revision = ?)",
                        Boolean.class,
                        scope.username(),
                        scope.revision()));
    }

    /** The winner seeds an empty directory atomically. Restarts never change an existing login. */
    public void initialize(java.util.function.Supplier<String> firstHash, Runnable fixtures) {
        tx.executeWithoutResult(
                status -> {
                    if (!"identity_service"
                            .equals(jdbc.queryForObject("SELECT current_user", String.class)))
                        throw new IllegalStateException("Unexpected identity database role.");
                    if (Boolean.TRUE.equals(
                            jdbc.queryForObject(
                                    "SELECT EXISTS (SELECT FROM identity_store.accounts WHERE"
                                            + " username = 'admin')",
                                    Boolean.class))) return;
                    if (jdbc.update(
                                    """
INSERT INTO identity_store.accounts(username,role,password_hash)
VALUES ('admin','ADMIN',?) ON CONFLICT (username) DO NOTHING
""",
                                    firstHash.get())
                            == 1) fixtures.run();
                });
    }

    public boolean create(UserScope scope, String hash) {
        return jdbc.update(
                        """
                        INSERT INTO identity_store.accounts
                            (username,password_hash,role,domain_id,tenant_id,subject_id,unit_id)
                        VALUES (?,?,?,?,?,?,?) ON CONFLICT (username) DO NOTHING
                        """,
                        scope.username(),
                        hash,
                        scope.role(),
                        scope.domainId(),
                        scope.tenantId(),
                        scope.subjectId(),
                        scope.unitId())
                == 1;
    }

    public boolean setEnabled(String username, boolean enabled) {
        return jdbc.update(
                        """
UPDATE identity_store.accounts SET enabled = ? WHERE username = ? AND role <> 'ADMIN'
""",
                        enabled,
                        username)
                == 1;
    }

    public boolean replacePassword(String username, String hash) {
        return jdbc.update(
                        """
UPDATE identity_store.accounts SET password_hash = ? WHERE username = ? AND role <> 'ADMIN'
""",
                        hash,
                        username)
                == 1;
    }
}
