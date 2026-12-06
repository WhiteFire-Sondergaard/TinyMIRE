package org.tinymire;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class CriticalAlerts {
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(1);
    private final MessagingService messaging;
    private final LongSupplier clock;
    private boolean sent;
    private long lastSent;
    private long suppressed;

    CriticalAlerts(MessagingService messaging, LongSupplier clock) {
        this.messaging = Objects.requireNonNull(messaging);
        this.clock = Objects.requireNonNull(clock);
    }

    synchronized void databaseFailure() {
        long now = clock.getAsLong();
        if (sent && now - lastSent < INTERVAL) {
            if (suppressed < Long.MAX_VALUE) suppressed++;
            return;
        }
        String text = "[System alert] A database failure may indicate a stability problem; see server log.";
        if (suppressed > 0) text += " Suppressed since last alert: " + suppressed + ".";
        if (messaging.critical(text) > 0) {
            sent = true;
            lastSent = now;
            suppressed = 0;
        }
    }
}
