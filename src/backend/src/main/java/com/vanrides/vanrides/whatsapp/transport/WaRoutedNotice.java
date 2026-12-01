package com.vanrides.vanrides.whatsapp.transport;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

interface WaRoutedNotice {
    boolean current(UUID outbox, String instance, boolean lock);

    List<Map<String, Object>> aliases(UUID outbox, String instance);

    default Instant deadline(UUID outbox) {
        return Instant.MAX;
    }
}
