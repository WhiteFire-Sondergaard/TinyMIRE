package org.tinymire;

import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;

final class MudServer implements Closeable {
    private static final Logger LOG = Logger.getLogger(MudServer.class.getName());
    private static final CommandMatcher COMMANDS = new CommandMatcher(List.of(
            new CommandMatcher.Command("help", false, List.of()),
            new CommandMatcher.Command("connect", false, List.of()),
            new CommandMatcher.Command("look", false, List.of()),
            new CommandMatcher.Command("go", false, List.of()),
            new CommandMatcher.Command("examine", false, List.of("@examine", "@ex")),
            new CommandMatcher.Command("@set", false, List.of()),
            new CommandMatcher.Command("@propset", false, List.of()),
            new CommandMatcher.Command("@action", false, List.of()),
            new CommandMatcher.Command("@create", false, List.of()),
            new CommandMatcher.Command("@dig", false, List.of()),
            new CommandMatcher.Command("@open", false, List.of()),
            new CommandMatcher.Command("@link", false, List.of()),
            new CommandMatcher.Command("@unlink", false, List.of()),
            new CommandMatcher.Command("@teleport", false, List.of()),
            new CommandMatcher.Command("@attach", false, List.of()),
            new CommandMatcher.Command("quit", false, List.of())));
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Semaphore slots;
    private final World world;
    private final Set<Socket> connections = new HashSet<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean serving = new AtomicBoolean();
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private final CountDownLatch stopped = new CountDownLatch(1);

    MudServer(ServerConfig config, World world) throws IOException {
        this.world = Objects.requireNonNull(world, "world");
        slots = new Semaphore(config.maxClients);
        try {
            for (ServerConfig.ListenerConfig listener : config.listeners) {
                listeners.add(ListenerFactory.open(listener));
                if (!listeners.getLast().getInetAddress().isLoopbackAddress()) {
                    throw new IOException("Listeners must bind to loopback addresses");
                }
            }
        } catch (IOException | RuntimeException e) {
            for (ServerSocket listener : listeners) {
                try {
                    listener.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            throw e;
        }
    }

    int getPort() {
        return getPort(0);
    }

    int getPort(int index) {
        return listeners.get(index).getLocalPort();
    }

    void serve() throws IOException {
        if (!serving.compareAndSet(false, true)) {
            throw new IllegalStateException("Server is already serving");
        }
        try {
            synchronized (connections) {
                if (!closed.get()) {
                    for (int i = 0; i < listeners.size(); i++) {
                        final ServerSocket listener = listeners.get(i);
                        Thread acceptor = new Thread(() -> accept(listener), "listener-" + i);
                        acceptor.start();
                    }
                }
            }
            try {
                stopped.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Server interrupted", e);
            }
            if (failure.get() != null) {
                throw failure.get();
            }
        } finally {
            close();
        }
    }

    private void accept(ServerSocket listener) {
        try {
            while (!closed.get()) {
                Socket socket = listener.accept();
                if (!slots.tryAcquire()) {
                    try (Socket rejected = socket) {
                        if (!(rejected instanceof SSLSocket)) {
                            new TelnetConnection(rejected.getInputStream(), rejected.getOutputStream())
                                    .sendLine("Server is full. Please try again later.");
                        }
                    } catch (IOException e) {
                        LOG.log(Level.FINE, "Unable to reject client", e);
                    }
                    continue;
                }
                try {
                    synchronized (connections) {
                        if (closed.get()) {
                            socket.close();
                            slots.release();
                            continue;
                        }
                        connections.add(socket);
                        try {
                            workers.execute(() -> handle(socket));
                        } catch (RejectedExecutionException e) {
                            connections.remove(socket);
                            throw e;
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    slots.release();
                    try {
                        socket.close();
                    } catch (IOException closeError) {
                        e.addSuppressed(closeError);
                    }
                    if (!closed.get()) {
                        LOG.log(Level.WARNING, "Unable to accept client", e);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!closed.get()) {
                failure.compareAndSet(null, e instanceof IOException
                        ? (IOException) e : new IOException("Listener failed", e));
                close();
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            if (client instanceof SSLSocket) {
                client.setSoTimeout(10000);
                ((SSLSocket) client).startHandshake();
                client.setSoTimeout(0);
            }
            Player player = new Player(client);
            synchronized (connections) {
                if (closed.get()) {
                    return;
                }
            }
            player.connection.sendLine("Testing only: passwords are ignored. No authentication or real security.");
            player.connection.sendLine("Connect with: connect <persona> <password>");
            player.connection.send("> ");
            while (true) {
                String line;
                try {
                    line = player.connection.readLine();
                } catch (TelnetConnection.LineTooLongException e) {
                    player.connection.sendLine("Input line is too long; disconnecting.");
                    break;
                }
                if (line == null) {
                    break;
                }
                if (!command(player, line)) {
                    break;
                }
                player.connection.send("> ");
            }
        } catch (IOException e) {
            if (!closed.get()) {
                LOG.log(Level.FINE, "Client disconnected or TLS handshake failed", e);
            }
        } finally {
            synchronized (connections) {
                connections.remove(socket);
            }
            slots.release();
        }
    }

    private boolean command(Player player, String input) throws IOException {
        String line = input.stripLeading();
        int space = line.indexOf(' ');
        String verb = space < 0 ? line : line.substring(0, space);
        String rawArgument = space < 0 ? "" : line.substring(space + 1).stripLeading();
        String argument = rawArgument.trim();
        if (verb.isEmpty()) {
            return true;
        }
        CommandMatcher.Result match = COMMANDS.match(verb);
        switch (match.status()) {
            case UNKNOWN -> {
                player.connection.sendLine("Unknown command. Type help for commands.");
                return true;
            }
            case AMBIGUOUS -> {
                player.connection.sendLine("Ambiguous command. Type more letters.");
                return true;
            }
            case FULL_NAME_REQUIRED -> {
                player.connection.sendLine("Type the full command name: " + match.command());
                return true;
            }
            case MATCH -> { }
        }
        if (player.actor == null && !match.command().equals("connect")
                && !match.command().equals("help") && !match.command().equals("quit")) {
            player.connection.sendLine("Connect first with: connect <persona> <password>");
            return true;
        }
        switch (match.command()) {
            case "help":
                player.connection.sendLine(player.actor == null
                        ? "Commands: help, connect <persona> <password>, quit"
                        : "Commands: help, look, go, examine, @set, @propset, @action, @create, @dig, "
                                + "@open, @link, @unlink, @teleport, @attach, quit");
                break;
            case "connect":
                connect(player, argument);
                break;
            case "look":
                showRoom(player);
                break;
            case "go":
                if (argument.isEmpty()) {
                    player.connection.sendLine("Go where?");
                } else {
                    move(player, argument);
                }
                break;
            case "examine":
                examine(player, argument);
                break;
            case "@set":
            case "@propset":
                changeProperty(player, rawArgument, match.command().equals("@propset"));
                break;
            case "@action":
            case "@create":
            case "@dig":
            case "@open":
            case "@link":
            case "@unlink":
            case "@teleport":
            case "@attach":
                build(player, match.command(), argument);
                break;
            case "quit":
                player.connection.sendLine("Goodbye!");
                return false;
            default:
                player.connection.sendLine("Unknown command. Type help for commands.");
        }
        return true;
    }

    private void build(Player player, String command, String argument) throws IOException {
        try {
            player.connection.sendLine(safeText(world.build(player.actor, command, argument)));
        } catch (IllegalArgumentException e) {
            player.connection.sendLine("Unable to build: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to execute building command", e);
            player.connection.sendLine("Unable to execute building command; see server log.");
        }
    }

    private void changeProperty(Player player, String argument, boolean typed) throws IOException {
        try {
            PropertyCommand command = PropertyCommand.parse(argument, typed);
            player.connection.sendLine(safeText(world.changeProperty(player.actor, command)));
        } catch (IllegalArgumentException e) {
            player.connection.sendLine("Invalid property: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to change property", e);
            player.connection.sendLine("Unable to change property; see server log.");
        }
    }

    private void connect(Player player, String argument) throws IOException {
        if (player.actor != null) {
            player.connection.sendLine("Already connected; quit before selecting another persona.");
            return;
        }
        int separator = argument.lastIndexOf(' ');
        if (separator <= 0 || argument.substring(0, separator).trim().isEmpty()) {
            player.connection.sendLine("Usage: connect <persona> <password>");
            return;
        }
        String name = argument.substring(0, separator).trim();
        try {
            Optional<UUID> actor = world.findPersona(name);
            if (actor.isEmpty()) {
                player.connection.sendLine("Persona not found, inactive, or ambiguous.");
                return;
            }
            player.actor = actor.get();
            showRoom(player);
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to select persona", e);
            player.connection.sendLine("Unable to select persona; see server log.");
        }
    }

    private void showRoom(Player player) throws IOException {
        try {
            World.Room room = world.look(player.actor);
            player.connection.sendLine("Persona: " + safeText(room.persona()));
            player.connection.sendLine("Room: " + safeText(room.name()));
            if (room.description() != null) {
                player.connection.sendLine(safeText(room.description()));
            }
            List<String> exits = new ArrayList<>();
            for (String exit : room.exits()) {
                exits.add(safeText(exit));
            }
            player.connection.sendLine("Exits: " + (exits.isEmpty() ? "(none)" : String.join(", ", exits)));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to look in experimental world", e);
            player.connection.sendLine("Unable to load the room; see server log.");
        }
    }

    private void examine(Player player, String argument) throws IOException {
        int separator = argument.indexOf('=');
        String target = (separator < 0 ? argument : argument.substring(0, separator)).trim();
        String pattern = separator < 0 ? "" : argument.substring(separator + 1).trim();
        try {
            for (String line : world.examine(player.actor, target, pattern)) {
                player.connection.sendLine(safeText(line));
            }
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to examine experimental world object", e);
            player.connection.sendLine("Unable to examine object; see server log.");
        } catch (IllegalArgumentException e) {
            player.connection.sendLine("Invalid property pattern: " + e.getMessage());
        }
    }

    private void move(Player player, String exit) throws IOException {
        try {
            switch (world.move(player.actor, exit)) {
                case MOVED -> showRoom(player);
                case NOT_FOUND -> player.connection.sendLine("No such exit here.");
                case AMBIGUOUS -> player.connection.sendLine("More than one exit has that name.");
                case UNAVAILABLE -> player.connection.sendLine("That exit has no supported destination.");
                case DENIED -> player.connection.sendLine("The experimental policy denied that move.");
            }
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to move in experimental world", e);
            player.connection.sendLine("Unable to move; see server log.");
        }
    }

    private static String safeText(String text) {
        return text.replaceAll("[\\p{Cntrl}]", "");
    }

    @Override
    public void close() {
        synchronized (connections) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            for (ServerSocket listener : listeners) {
                try {
                    listener.close();
                } catch (IOException e) {
                    LOG.log(Level.WARNING, "Unable to close listener", e);
                }
            }
            for (Socket socket : connections) {
                try {
                    socket.close();
                } catch (IOException e) {
                    LOG.log(Level.FINE, "Unable to close client socket", e);
                }
            }
            workers.shutdownNow();
            stopped.countDown();
        }
    }

    private static final class Player {
        final TelnetConnection connection;
        UUID actor;

        Player(Socket socket) throws IOException {
            this.connection = new TelnetConnection(socket.getInputStream(), socket.getOutputStream());
        }
    }
}
