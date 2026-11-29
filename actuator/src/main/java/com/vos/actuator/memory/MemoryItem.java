package com.vos.actuator.memory;

/**
 * One OwnerMemory item (§3.11): the fact text, the owner turn that wrote it, when it was written and
 * when a lookup last released it. Immutable; a use or an edit makes a new item with the same id.
 */
public record MemoryItem(String id, String fact, String sourceTurnId, long createdMs, long lastUsedMs) {
    MemoryItem withLastUsed(long ms) {
        return new MemoryItem(id, fact, sourceTurnId, createdMs, ms);
    }

    MemoryItem withFact(String newFact, String turnId) {
        return new MemoryItem(id, newFact, turnId, createdMs, lastUsedMs);
    }
}
