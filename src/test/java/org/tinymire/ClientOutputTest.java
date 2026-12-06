package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ClientOutputTest {
    @Test(timeout = 5000)
    public void fullQueueDropsCriticalAlertsWithoutClosingTheConnection() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Socket socket = new Socket() {
            @Override
            public synchronized void close() {
                closed.countDown();
            }
        };
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                writing.countDown();
                try {
                    if (!closed.await(3, TimeUnit.SECONDS)) throw new IOException("Test output did not close");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted", e);
                }
                throw new IOException("Closed");
            }
        };
        ClientOutput output = new ClientOutput(new TelnetConnection(new ByteArrayInputStream(new byte[0]), blocked),
                socket);
        try {
            output.response("blocked", false);
            assertTrue(writing.await(2, TimeUnit.SECONDS));
            OutboundMessage message = new OutboundMessage(OutboundMessage.Kind.CRITICAL, null, "alert");
            for (int i = 0; i < 128; i++) assertTrue(output.deliverCritical(message));
            assertFalse(output.deliverCritical(message));
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS));
        } finally {
            output.close();
        }
    }

    @Test(timeout = 5000)
    public void blockedClientIsClosedWhenItsOutputQueueFills() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Socket socket = new Socket() {
            @Override
            public synchronized void close() {
                closed.countDown();
            }
        };
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                writing.countDown();
                try {
                    if (!closed.await(3, TimeUnit.SECONDS)) {
                        throw new IOException("Test output did not close");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted", e);
                }
                throw new IOException("Closed");
            }
        };
        ClientOutput output = new ClientOutput(new TelnetConnection(new ByteArrayInputStream(new byte[0]), blocked),
                socket);
        try {
            output.response("blocked", false);
            assertTrue(writing.await(2, TimeUnit.SECONDS));
            OutboundMessage message = new OutboundMessage(OutboundMessage.Kind.ROOM, UUID.randomUUID(), "message");
            for (int i = 0; i < 129; i++) {
                output.deliver(message);
            }
            assertTrue(closed.await(2, TimeUnit.SECONDS));
        } finally {
            output.close();
        }
    }

    @Test
    public void responseBufferRejectsOverflowWithoutChangingExistingOutput() throws Exception {
        ResponseBuffer response = new ResponseBuffer(5);
        response.append("abc");
        try {
            response.append("def");
            fail("Expected response limit");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("limit"));
        }
        assertEquals("abc", response.take());
        response.append("12345");
        assertEquals("12345", response.take());
    }
}
