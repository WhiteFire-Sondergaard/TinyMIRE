package org.tinymire;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.logging.Level;
import java.util.logging.Logger;

final class ClientOutput implements MessagingService.Recipient {
    private static final Logger LOG = Logger.getLogger(ClientOutput.class.getName());
    static final int MAX_QUEUED_CHARS = 1048576;
    private static final int MAX_EVENTS = 128;
    private enum Type { RESPONSE, MESSAGE, FINISH }
    private record Event(Type type, String text, OutboundMessage message) { }

    private final TelnetConnection connection;
    private final Socket socket;
    private final BlockingQueue<Event> events = new ArrayBlockingQueue<>(MAX_EVENTS);
    private final Thread writer;
    private int queuedChars;
    private boolean closed;

    ClientOutput(TelnetConnection connection, Socket socket) {
        this.connection = connection;
        this.socket = socket;
        writer = Thread.ofVirtual().name("client-output").start(this::write);
    }

    void response(String text, boolean finish) throws IOException {
        enqueue(new Event(finish ? Type.FINISH : Type.RESPONSE, text, null));
    }

    @Override
    public void deliver(OutboundMessage message) {
        try {
            enqueue(new Event(Type.MESSAGE, message.text(), message));
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Unable to queue message for client; closing connection", e);
            Thread.startVirtualThread(this::closeSocket);
        }
    }

    @Override
    public synchronized boolean deliverCritical(OutboundMessage message) {
        if (closed) return false;
        int size = message.text().length();
        if (size > MAX_QUEUED_CHARS - queuedChars
                || !events.offer(new Event(Type.MESSAGE, message.text(), message))) {
            LOG.warning("Unable to queue critical alert for client");
            return false;
        }
        queuedChars += size;
        return true;
    }

    private synchronized void enqueue(Event event) throws IOException {
        if (closed) {
            throw new IOException("Client output is closed");
        }
        int size = event.text().length();
        if (size > MAX_QUEUED_CHARS - queuedChars || !events.offer(event)) {
            closed = true;
            LOG.warning("Client output queue is full; closing connection");
            throw new IOException("Client output queue is full");
        }
        queuedChars += size;
    }

    private void write() {
        try {
            while (true) {
                Event event = events.take();
                synchronized (this) {
                    queuedChars -= event.text().length();
                }
                switch (event.type()) {
                    case RESPONSE -> connection.send(event.text());
                    case MESSAGE -> connection.send(event.message().text() + "\r\n");
                    case FINISH -> {
                        connection.send(event.text());
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            LOG.log(Level.FINE, "Unable to write client output", e);
        } finally {
            synchronized (this) {
                closed = true;
            }
            closeSocket();
        }
    }

    void finish() throws InterruptedException {
        writer.join(2000);
    }

    void close() {
        synchronized (this) {
            closed = true;
        }
        writer.interrupt();
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException e) {
            LOG.log(Level.FINE, "Unable to close client socket", e);
        }
    }
}
