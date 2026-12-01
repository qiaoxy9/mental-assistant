CREATE TABLE app_account (
    username VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    password_hash CHAR(60) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE account_memory (
    username VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    note VARCHAR(1000) CHARACTER SET utf8mb4 NOT NULL,
    FOREIGN KEY (username) REFERENCES app_account(username) ON DELETE CASCADE
);
