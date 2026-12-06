package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class CriticalAlertsTest {
    @Test
    public void alertsUseConnectedWizardSessionsAndReportSuppressedFailures() {
        MessagingService messaging = new MessagingService(null);
        AtomicLong clock = new AtomicLong();
        CriticalAlerts alerts = new CriticalAlerts(messaging, clock::get);
        UUID wizard = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        List<OutboundMessage> first = new ArrayList<>();
        List<OutboundMessage> second = new ArrayList<>();
        List<OutboundMessage> nonWizard = new ArrayList<>();
        MessagingService.Recipient firstSession = first::add;
        MessagingService.Recipient secondSession = second::add;
        messaging.register(wizard, firstSession);
        messaging.register(wizard, secondSession);
        messaging.register(other, nonWizard::add);
        messaging.wizardStatus(wizard, true);

        alerts.databaseFailure();
        assertEquals(1, first.size());
        assertEquals(first, second);
        assertTrue(nonWizard.isEmpty());
        assertEquals(OutboundMessage.Kind.CRITICAL, first.getFirst().kind());
        assertFalse(first.getFirst().text().contains("SELECT"));
        alerts.databaseFailure();
        clock.set(TimeUnit.MINUTES.toNanos(1) - 1);
        alerts.databaseFailure();
        assertEquals(1, first.size());
        messaging.unregister(wizard, secondSession);
        clock.incrementAndGet();
        alerts.databaseFailure();
        assertEquals(2, first.size());
        assertEquals(1, second.size());
        assertTrue(first.getLast().text().contains("Suppressed since last alert: 2."));

        messaging.wizardStatus(wizard, false);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        alerts.databaseFailure();
        assertEquals(2, first.size());
        messaging.wizardStatus(other, true);
        alerts.databaseFailure();
        assertEquals(1, nonWizard.size());
        messaging.unregister(wizard, firstSession);
        messaging.register(wizard, firstSession);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        alerts.databaseFailure();
        assertEquals(2, first.size());
        assertEquals(2, nonWizard.size());
    }

    @Test
    public void failedDeliveryDoesNotConsumeRateLimitOrSuppressedCount() {
        MessagingService messaging = new MessagingService(null);
        AtomicLong clock = new AtomicLong();
        CriticalAlerts alerts = new CriticalAlerts(messaging, clock::get);
        UUID wizard = UUID.randomUUID();
        List<OutboundMessage> messages = new ArrayList<>();
        MessagingService.Recipient rejected = new MessagingService.Recipient() {
            public void deliver(OutboundMessage message) { }
            public boolean deliverCritical(OutboundMessage message) { return false; }
        };
        alerts.databaseFailure();
        messaging.register(wizard, rejected);
        messaging.wizardStatus(wizard, true);
        alerts.databaseFailure();
        MessagingService.Recipient recipient = messages::add;
        messaging.register(wizard, recipient);
        alerts.databaseFailure();
        assertEquals(1, messages.size());
        alerts.databaseFailure();
        messaging.unregister(wizard, recipient);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        alerts.databaseFailure();
        messaging.register(wizard, recipient);
        alerts.databaseFailure();
        assertTrue(messages.getLast().text().contains("Suppressed since last alert: 1."));
    }

    @Test(timeout = 5000)
    public void concurrentFailuresProduceOneAlertAndAnAccurateSuppressedCount() throws Exception {
        MessagingService messaging = new MessagingService(null);
        UUID wizard = UUID.randomUUID();
        List<OutboundMessage> messages = Collections.synchronizedList(new ArrayList<>());
        messaging.register(wizard, messages::add);
        messaging.wizardStatus(wizard, true);
        AtomicLong clock = new AtomicLong();
        CriticalAlerts alerts = new CriticalAlerts(messaging, clock::get);
        try (var workers = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 100; i++) tasks.add(workers.submit(alerts::databaseFailure));
            for (var task : tasks) task.get();
        }
        assertEquals(1, messages.size());
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        alerts.databaseFailure();
        assertTrue(messages.getLast().text().contains("Suppressed since last alert: 99."));
    }
}
