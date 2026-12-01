package com.example.mental;

import java.util.List;

interface ConversationMemory {
    record StoredTurn(String user, String assistant) {}
    record Snapshot(String summary, List<StoredTurn> turns) {
        public Snapshot {
            turns = List.copyOf(turns);
        }
    }

    Snapshot EMPTY = new Snapshot("", List.of());

    Snapshot load(String id);
    void save(String id, Snapshot snapshot);
    void delete(String id);
}
