package com.example.texttosql.service.question;

import com.example.texttosql.dto.QueryResult;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** The only business-query executor. The caller must supply independently approved SQL. */
@Component
public class SafeQueryExecutor {
    private static final Logger log = LoggerFactory.getLogger(SafeQueryExecutor.class);
    private static final int MAX_ROWS = 200;
    private static final String BIND_SCOPE =
            """
SELECT set_config('app.role', ?, true), set_config('app.tenant', ?, true),
       set_config('app.subject', ?, true), set_config('app.unit', ?, true),
       set_config('statement_timeout', '2s', true),
       set_config('lock_timeout', '1s', true),
       set_config('search_path', 'pg_catalog', true),
       set_config('work_mem', '4MB', true),
       set_config('max_parallel_workers_per_gather', '0', true)
WHERE current_user = 'question_reader' AND current_setting('transaction_read_only') = 'on'
""";

    // This dedicated DataSource is deliberately private. Never replace the publisher bean.
    private final DriverManagerDataSource reader;
    private final TransactionTemplate transactions;

    private final QueryCostGuard costs;

    SafeQueryExecutor(String url, String password) {
        this(url, password, new QueryCostGuard(100000, 1000000, 128, 24, 32));
    }

    @Autowired
    SafeQueryExecutor(
            @Value("${spring.datasource.url}") String url,
            @Value("${QUERY_DB_PASSWORD:}") String password,
            QueryCostGuard costs) {
        this.costs = costs;
        reader = new DriverManagerDataSource(url, "question_reader", password);
        var properties = new java.util.Properties();
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "6");
        properties.setProperty("prepareThreshold", "0");
        reader.setConnectionProperties(properties);
        var manager = new DataSourceTransactionManager(reader);
        manager.setEnforceReadOnly(true);
        transactions = new TransactionTemplate(manager);
        transactions.setReadOnly(true);
    }

    QueryResult execute(ApprovedQuery query, UserScope scope, int maximumRows) {
        return execute(query, scope, maximumRows, () -> {});
    }

    QueryResult execute(ApprovedQuery query, UserScope scope, int maximumRows, Runnable beforeRead) {
        if (reader.getPassword() == null || reader.getPassword().isBlank()) {
            throw new DataAccessResourceFailureException("Reporting database is not configured.");
        }
        if (scope == null
                || scope.role() == null
                || scope.role().isBlank()
                || scope.tenantId() <= 0
                || (scope.subjectId() == null) == (scope.unitId() == null)
                || (scope.subjectId() != null && scope.subjectId() <= 0)
                || (scope.unitId() != null && scope.unitId() <= 0)) {
            throw new IllegalArgumentException("A single verified subject or unit is required.");
        }
        if (maximumRows < 1)
            throw new IllegalArgumentException("A positive row limit is required.");
        int cap = Math.min(maximumRows, MAX_ROWS);
        log.debug("Executing validated read-only report with row limit={}", cap);
        return Objects.requireNonNull(
                transactions.execute(
                        status -> {
                            // queryForObject requires one row. A different database role or a
                            // writable transaction stops here, before issuing any business SQL.
                            // SET LOCAL and the SELECT share the same Spring-bound JDBC connection.
                            var jdbc = new JdbcTemplate(reader);
                            jdbc.queryForObject(
                                    BIND_SCOPE,
                                    (rs, row) -> Boolean.TRUE,
                                    scope.role(),
                                    Long.toString(scope.tenantId()),
                                    Objects.toString(scope.subjectId(), ""),
                                    Objects.toString(scope.unitId(), ""));
                            // A missing/disabled database policy boundary must never widen an
                            // answer.
                            for (String relation : query.relations()) {
                                Boolean active =
                                        jdbc.queryForObject(
                                                "SELECT pg_catalog.row_security_active(CAST(? AS"
                                                    + " regclass))",
                                                Boolean.class,
                                                relation);
                                if (!Boolean.TRUE.equals(active)) throw Decision.forbidden();
                            }
                            jdbc.setMaxRows(cap + 1);
                            var named = new NamedParameterJdbcTemplate(jdbc);
                            costs.verify(named, query);
                            jdbc.setFetchSize(Math.min(50, cap + 1));
                            beforeRead.run();
                            return named.query(
                                    query.sql(),
                                    query.parameters(),
                                    rs -> {
                                        return collect(rs, cap);
                                    });
                        }));
    }

    private static QueryResult collect(ResultSet rs, int cap) throws SQLException {
        var metadata = rs.getMetaData();
        int count = metadata.getColumnCount();
        var columns = new ArrayList<String>(count);
        for (int i = 1; i <= count; i++) columns.add(metadata.getColumnLabel(i));
        var rows = new ArrayList<List<Object>>();
        while (rows.size() < cap && rs.next()) {
            var row = new ArrayList<Object>(count);
            for (int i = 1; i <= count; i++) {
                Object value = rs.getObject(i);
                row.add(value instanceof java.sql.Date date ? date.toLocalDate() : value);
            }
            // An unavailable value (e.g. zero denominator) must remain JSON null.
            rows.add(Collections.unmodifiableList(row));
        }
        boolean truncated = rows.size() == cap && rs.next();
        log.debug("Report completed rows={} truncated={}", rows.size(), truncated);
        return new QueryResult(List.copyOf(columns), List.copyOf(rows), rows.size(), truncated);
    }
}
