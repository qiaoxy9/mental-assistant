ALTER TABLE conversation_memory
    ADD COLUMN updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ADD INDEX conversation_memory_updated_at (updated_at);
