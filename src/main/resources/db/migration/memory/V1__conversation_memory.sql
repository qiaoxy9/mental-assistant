CREATE TABLE IF NOT EXISTS conversation_memory (
    session_id VARBINARY(400) PRIMARY KEY,
    snapshot JSON NOT NULL
);
