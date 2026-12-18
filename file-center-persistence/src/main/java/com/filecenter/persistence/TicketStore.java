package com.filecenter.persistence;

import java.time.Duration;

public interface TicketStore {
    void put(String key, String value, Duration ttl);
    String get(String key);
}
