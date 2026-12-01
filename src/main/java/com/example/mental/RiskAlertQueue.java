package com.example.mental;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import static com.example.mental.Contracts.*;

@Component
@Profile("mysql-memory")
final class RiskAlertQueue {
    private static final int MAX_ATTEMPTS = 5;
    private static final String VIEW_COLUMNS =
        "event_id, status, attempts, error_code, receipt_status, created_at, updated_at";
    private final DataSource pool;
    private final AlertPort alerts;
    private RuntimeMetrics metrics;

    @org.springframework.beans.factory.annotation.Autowired
    void configureMetrics(RuntimeMetrics metrics) { this.metrics = metrics; }

    RiskAlertQueue(DataSource pool, AlertPort alerts) {
        this.pool = pool;
        this.alerts = alerts;
    }

    AlertStatus enqueue() {
        if (!alerts.configured()) return new AlertStatus("NOT_CONFIGURED", null);
        String id = UUID.randomUUID().toString();
        try (var connection = pool.getConnection()) {
            update(connection, """
                INSERT INTO risk_alert_outbox (event_id, session_ref, status)
                VALUES (?, ?, 'PENDING')
                """, id, UUID.randomUUID().toString());
            return new AlertStatus("PENDING", id);
        } catch (SQLException e) {
            LoggerFactory.getLogger(RiskAlertQueue.class).warn("Risk alert queue write failed ({})",
                e.getClass().getSimpleName());
            return new AlertStatus("ALERT_QUEUE_UNAVAILABLE", null);
        }
    }

    @Scheduled(fixedDelayString = "${app.alert-poll-interval:1s}", initialDelayString = "${app.alert-poll-interval:1s}")
    void dispatch() {
        refreshBacklog();
        if (!alerts.configured()) return;
        try {
            Job job = claim();
            if (job == null) return;
            String error;
            try {
                error = "TOOL_ACCEPTED".equals(alerts.notifyRisk(job.id(), job.sessionRef()))
                    ? null : "MCP_TOOL_REJECTED";
            } catch (McpRiskClient.Failure e) {
                error = e.getMessage();
            } catch (RuntimeException e) {
                error = "MCP_TRANSPORT_FAILURE";
            }
            finish(job, error);
        } catch (SQLException e) {
            LoggerFactory.getLogger(RiskAlertQueue.class).warn("Risk alert worker storage failed ({})",
                e.getClass().getSimpleName());
        }
    }

    private void refreshBacklog() {
        if (metrics == null) return;
        try (var connection = pool.getConnection();
             var query = connection.prepareStatement("""
                 SELECT COUNT(*) FROM risk_alert_outbox WHERE status IN ('PENDING','SENDING')
                 """);
             var rows = query.executeQuery()) {
            if (rows.next()) metrics.alertBacklog(rows.getLong(1));
        } catch (SQLException e) {
            metrics.alertBacklog(-1);
        }
    }

    private Job claim() throws SQLException {
        String lease = UUID.randomUUID().toString();
        try (var connection = pool.getConnection()) {
            update(connection, """
                UPDATE risk_alert_outbox SET status='DEAD', lease_id=NULL, error_code='LEASE_EXPIRED'
                WHERE status='SENDING' AND due_at <= CURRENT_TIMESTAMP(6) AND attempts >= ?
                """, MAX_ATTEMPTS);
            int claimed = update(connection, """
                UPDATE risk_alert_outbox
                SET status='SENDING', lease_id=?, attempts=attempts+1,
                    due_at=TIMESTAMPADD(SECOND, 180, CURRENT_TIMESTAMP(6))
                WHERE status IN ('PENDING','SENDING') AND due_at <= CURRENT_TIMESTAMP(6) AND attempts < ?
                ORDER BY due_at, event_id LIMIT 1
                """, lease, MAX_ATTEMPTS);
            if (claimed == 0) return null;
            try (var query = prepare(connection,
                    "SELECT event_id, session_ref, attempts FROM risk_alert_outbox WHERE lease_id=?", lease);
                 var rows = query.executeQuery()) {
                return rows.next() ? new Job(rows.getString(1), rows.getString(2), rows.getInt(3), lease) : null;
            }
        }
    }

    private void finish(Job job, String error) throws SQLException {
        String status = error == null ? "TOOL_ACCEPTED" : job.attempts() >= MAX_ATTEMPTS ? "DEAD" : "PENDING";
        int delay = 5 * (1 << (job.attempts() - 1));
        try (var connection = pool.getConnection()) {
            update(connection, """
                UPDATE risk_alert_outbox SET status=?, error_code=?, lease_id=NULL,
                    due_at=TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE event_id=? AND lease_id=? AND status='SENDING'
                """, status, error, delay, job.id(), job.lease());
        }
    }

    List<View> find(String eventId) throws SQLException {
        try (var connection = pool.getConnection();
             var query = eventId == null
                 ? prepare(connection, "SELECT " + VIEW_COLUMNS +
                     " FROM risk_alert_outbox ORDER BY created_at DESC, event_id DESC LIMIT 50")
                 : prepare(connection, "SELECT " + VIEW_COLUMNS + " FROM risk_alert_outbox WHERE event_id=?", eventId);
             var rows = query.executeQuery()) {
            List<View> result = new ArrayList<>();
            while (rows.next()) {
                result.add(new View(rows.getString(1), rows.getString(2), rows.getInt(3),
                    rows.getString(4), rows.getString(5),
                    rows.getTimestamp(6).toInstant(), rows.getTimestamp(7).toInstant()));
            }
            return result;
        }
    }

    List<Audit> audit(String id) throws SQLException {
        try (var connection = pool.getConnection();
             var query = prepare(connection, """
                 SELECT actor, action, created_at FROM risk_alert_audit
                 WHERE event_id=? ORDER BY audit_id DESC LIMIT 50
                 """, id);
             var rows = query.executeQuery()) {
            List<Audit> result = new ArrayList<>();
            while (rows.next()) result.add(new Audit(rows.getString(1), rows.getString(2), rows.getTimestamp(3).toInstant()));
            return result;
        }
    }

    boolean retry(String id, String actor) throws SQLException {
        return transition(id, actor, "RETRY", """
            UPDATE risk_alert_outbox
            SET status='PENDING', attempts=0, due_at=CURRENT_TIMESTAMP(6), error_code=NULL
            WHERE event_id=? AND status='DEAD'
            """, id);
    }

    boolean confirm(String id, String actor) throws SQLException {
        return transition(id, actor, "CONFIRM", """
            UPDATE risk_alert_outbox SET status='MANUALLY_CONFIRMED'
            WHERE event_id=? AND status IN ('DEAD','TOOL_ACCEPTED','DELIVERY_FAILED')
            """, id);
    }

    boolean receipt(String id, String receiptId, boolean delivered) throws SQLException {
        String status = delivered ? "DELIVERED" : "DELIVERY_FAILED";
        if (transition(id, "receipt-provider", status, """
            UPDATE risk_alert_outbox SET status=?, receipt_id=?, receipt_status=?, lease_id=NULL, error_code=NULL
            WHERE event_id=? AND attempts > 0 AND
              (status IN ('SENDING','TOOL_ACCEPTED','DEAD','MANUALLY_CONFIRMED')
               OR (status='PENDING' AND error_code IS NOT NULL)
               OR (status='DELIVERY_FAILED' AND ?='DELIVERED'))
              AND (receipt_status IS NULL OR (receipt_status='DELIVERY_FAILED' AND ?='DELIVERED'))
            """, status, receiptId, status, id, status, status)) return true;
        try (var connection = pool.getConnection();
             var query = prepare(connection,
                 "SELECT 1 FROM risk_alert_outbox WHERE event_id=? AND receipt_id=? AND receipt_status=?",
                 id, receiptId, status);
             var rows = query.executeQuery()) {
            return rows.next();
        }
    }

    private boolean transition(String id, String actor, String action, String sql, Object... args) throws SQLException {
        try (var connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try {
                boolean changed = update(connection, sql, args) == 1;
                if (changed) {
                    update(connection, "INSERT INTO risk_alert_audit (event_id, actor, action) VALUES (?, ?, ?)",
                        id, actor, action);
                }
                connection.commit();
                return changed;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var statement = prepare(c, sql, args)) {
            return statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        var statement = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        } catch (SQLException e) {
            statement.close();
            throw e;
        }
    }

    private record Job(String id, String sessionRef, int attempts, String lease) {}
    record View(String eventId, String status, int attempts, String errorCode, String receiptStatus,
                Instant createdAt, Instant updatedAt) {}
    record Audit(String actor, String action, Instant createdAt) {}
}
