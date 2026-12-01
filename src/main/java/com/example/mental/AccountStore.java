package com.example.mental;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("production & mysql-memory")
final class AccountStore {
    private final DataSource pool;

    AccountStore(DataSource pool) { this.pool = pool; }

    String passwordHash(String username) throws SQLException {
        return read("SELECT password_hash FROM app_account WHERE username=?", username, null);
    }

    boolean register(String username, String hash) throws SQLException {
        try (var connection = pool.getConnection();
             var query = connection.prepareStatement("INSERT INTO app_account(username,password_hash) VALUES (?,?)")) {
            query.setString(1, username);
            query.setString(2, hash);
            return query.executeUpdate() == 1;
        } catch (java.sql.SQLIntegrityConstraintViolationException e) {
            if (e.getErrorCode() == 1062) return false;
            throw e;
        }
    }

    String note(String username) throws SQLException {
        return read("SELECT note FROM account_memory WHERE username=?", username, "");
    }

    private String read(String sql, String username, String fallback) throws SQLException {
        try (var connection = pool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setString(1, username);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : fallback;
            }
        }
    }

    boolean saveNote(String username, String note) throws SQLException {
        try (var connection = pool.getConnection(); var query = connection.prepareStatement(note.isEmpty()
            ? "DELETE FROM account_memory WHERE username=?"
            : """
                INSERT INTO account_memory(username,note)
                SELECT username, ? FROM app_account WHERE username=?
                ON DUPLICATE KEY UPDATE note=?
                """)) {
            if (note.isEmpty()) {
                query.setString(1, username);
                query.executeUpdate();
            } else {
                query.setString(1, note);
                query.setString(2, username);
                query.setString(3, note);
                query.executeUpdate();
            }
            return true;
        }
    }
}
