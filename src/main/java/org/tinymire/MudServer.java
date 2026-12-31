package org.tinymire;

import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;

final class MudServer implements Closeable {
    private static final Logger LOG = Logger.getLogger(MudServer.class.getName());
    private static final CommandMatcher COMMANDS = new CommandMatcher(List.of(
            new CommandMatcher.Command("help", false, List.of(), true),
            new CommandMatcher.Command("connect", false, List.of()),
            new CommandMatcher.Command("look", false,
                    List.of("lookat", "looat", "loat", "lat", "read", "rea", "re"), true),
            new CommandMatcher.Command("go", false, List.of(), true),
            new CommandMatcher.Command("home", false, List.of()),
            new CommandMatcher.Command("say", false, List.of(), true),
            new CommandMatcher.Command("pose", false, List.of(), true),
            new CommandMatcher.Command("examine", false, List.of("@examine", "@ex"), true),
            new CommandMatcher.Command("inventory", false, List.of(), true),
            new CommandMatcher.Command("@exits", false, List.of()),
            new CommandMatcher.Command("@find", false, List.of()),
            new CommandMatcher.Command("@owned", false, List.of()),
            new CommandMatcher.Command("@contents", false, List.of()),
            new CommandMatcher.Command("@entrances", false, List.of()),
            new CommandMatcher.Command("@name", false, List.of()),
            new CommandMatcher.Command("@chown", false, List.of()),
            new CommandMatcher.Command("@set", false, List.of()),
            new CommandMatcher.Command("@propset", false, List.of()),
            new CommandMatcher.Command("@describe", false, List.of()),
            new CommandMatcher.Command("@rdescribe", false, List.of()),
            new CommandMatcher.Command("@success", false, List.of()),
            new CommandMatcher.Command("@osuccess", false, List.of()),
            new CommandMatcher.Command("@fail", false, List.of()),
            new CommandMatcher.Command("@ofail", false, List.of()),
            new CommandMatcher.Command("@drop", false, List.of()),
            new CommandMatcher.Command("@odrop", false, List.of()),
            new CommandMatcher.Command("@action", false, List.of()),
            new CommandMatcher.Command("@create", false, List.of("@c")),
            new CommandMatcher.Command("@dig", false, List.of()),
            new CommandMatcher.Command("@open", false, List.of()),
            new CommandMatcher.Command("@link", false, List.of()),
            new CommandMatcher.Command("@unlink", false, List.of()),
            new CommandMatcher.Command("@teleport", false, List.of()),
            new CommandMatcher.Command("@attach", false, List.of()),
            new CommandMatcher.Command("@program", false, List.of()),
            new CommandMatcher.Command("@capability", false, List.of()),
            new CommandMatcher.Command("@register", false,
                    List.of("@registe", "@regist", "@regis", "@regi", "@reg")),
            new CommandMatcher.Command("quit", false, List.of())));
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Semaphore slots;
    private final World world;
    private final MessagingService messaging;
    private final CriticalAlerts criticalAlerts;
    private final Object wizardStatusLock = new Object();
    private final Set<Socket> connections = new HashSet<>();
    private final Map<UUID, Integer> personaConnections = new HashMap<>();
    private final Map<UUID, EditorSession> editors = new HashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean serving = new AtomicBoolean();
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private final CountDownLatch stopped = new CountDownLatch(1);

    MudServer(ServerConfig config, World world) throws IOException {
        this(config, world, System::nanoTime);
    }

    MudServer(ServerConfig config, World world, LongSupplier clock) throws IOException {
        this.world = Objects.requireNonNull(world, "world");
        this.messaging = new MessagingService(world);
        this.criticalAlerts = new CriticalAlerts(messaging, clock);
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
        Player player = null;
        try (Socket client = socket) {
            try {
                if (world.isAddressBlocked(client.getInetAddress())) {
                    return;
                }
            } catch (SQLException e) {
                LOG.log(Level.WARNING, "Unable to check connection block", e);
                criticalAlerts.databaseFailure();
                return;
            }
            if (client instanceof SSLSocket) {
                client.setSoTimeout(10000);
                ((SSLSocket) client).startHandshake();
                client.setSoTimeout(0);
            }
            player = new Player(client);
            synchronized (connections) {
                if (closed.get()) {
                    return;
                }
            }
            if (!(client instanceof SSLSocket)) {
                player.sendLine("WARNING: This connection is unencrypted. People outside the server's control");
                player.sendLine("may monitor your traffic and see your password in plaintext. Use TLS if possible.");
            }
            player.sendLine("Testing only: authorization is permissive. No real security.");
            player.sendLine("Connect with: connect <persona> <password>");
            player.flush(false);
            while (true) {
                TelnetConnection.InputLine line = player.connection.readLine();
                if (line == null) {
                    break;
                }
                if (line.truncated() && player.editor == null) {
                    player.sendLine("Warning: input line was truncated; part of your command was discarded.");
                }
                boolean keepOpen;
                try {
                    if (player.editor != null) {
                        editorInput(player, line);
                        keepOpen = true;
                    } else {
                        keepOpen = command(player, line);
                    }
                } catch (ResponseBuffer.LimitExceededException e) {
                    LOG.log(Level.WARNING, "Client response exceeded its output limit", e);
                    player.response.take();
                    if (line.truncated()) {
                        player.sendLine("Warning: input line was truncated; part of your command was discarded.");
                    }
                    player.sendLine("Response exceeded the output limit.");
                    keepOpen = true;
                }
                player.flush(!keepOpen);
                if (!keepOpen) {
                    if (player.actor != null) {
                        messaging.unregister(player.actor, player.output);
                    }
                    try {
                        player.output.finish();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    break;
                }
            }
        } catch (IOException e) {
            if (!closed.get()) {
                LOG.log(Level.FINE, "Client disconnected or TLS handshake failed", e);
            }
        } finally {
            if (player != null) {
                if (player.actor != null) {
                    messaging.unregister(player.actor, player.output);
                    disconnectEditor(player);
                }
                player.output.close();
            }
            synchronized (connections) {
                connections.remove(socket);
            }
            slots.release();
        }
    }

    private boolean command(Player player, TelnetConnection.InputLine input) throws IOException {
        String line = input.text().stripLeading();
        if (line.startsWith(":")) {
            line = "pose " + line.substring(1);
        } else if (line.startsWith("\"")) {
            line = "say " + line.substring(1);
        }
        int space = line.indexOf(' ');
        String verb = space < 0 ? line : line.substring(0, space);
        String rawArgument = space < 0 ? "" : line.substring(space + 1).stripLeading();
        String argument = rawArgument.trim();
        if (verb.isEmpty()) {
            return true;
        }
        CommandMatcher.Result match = COMMANDS.match(verb);
        if (player.actor != null) {
            boolean protectedBuiltin = match.command() == null
                    ? COMMANDS.hasProtectedCandidate(verb)
                    : !COMMANDS.overridable(match.command());
            if (!protectedBuiltin) {
                if (tryMove(player, line, COMMANDS.isExactMatch(verb), input)) {
                    return true;
                }
            }
        }
        switch (match.status()) {
            case UNKNOWN -> {
                player.sendLine("Unknown command. Type help for commands.");
                return true;
            }
            case AMBIGUOUS -> {
                player.sendLine("Ambiguous command. Type more letters.");
                return true;
            }
            case FULL_NAME_REQUIRED -> {
                player.sendLine("Type the full command name: " + match.command());
                return true;
            }
            case MATCH -> { }
        }
        if (match.command().equals("connect") && (input.truncated() || input.rejected() || input.loginTransformed())) {
            player.sendLine("Invalid persona or password.");
            return true;
        }
        if (player.actor == null && !match.command().equals("connect")
                && !match.command().equals("help") && !match.command().equals("quit")) {
            player.sendLine("Connect first with: connect <persona> <password>");
            return true;
        }
        switch (match.command()) {
            case "help":
                player.sendLine(player.actor == null
                        ? "Commands: help, connect <persona> <password>, quit"
                        : "Commands: help, look, go, home, say, pose, examine, inventory, @exits, @name, @chown, "
                                + "@find, @owned, @contents, @entrances, @set, @propset, @action, @create, @dig, "
                                + "@open, @link, @unlink, @teleport, @attach, @program, @capability, @register, "
                                + "@describe, @rdescribe, @success, @osuccess, @fail, @ofail, @drop, @odrop, quit");
                break;
            case "connect":
                connect(player, argument);
                break;
            case "look":
                String target = argument;
                if (target.equalsIgnoreCase("at")) target = "";
                else if (target.regionMatches(true, 0, "at ", 0, 3)) target = target.substring(3).trim();
                showLook(player, target, new World.LookCommand(
                        new World.CommandInput(input.text(), input.truncated(), input.rejected()),
                        verb, space < 0 ? "" : line.substring(space + 1)));
                break;
            case "go":
                if (argument.isEmpty()) {
                    player.sendLine("Go where?");
                } else {
                    move(player, rawArgument, input);
                }
                break;
            case "home":
                home(player, argument);
                break;
            case "say":
            case "pose":
                speak(player, match.command(), argument);
                break;
            case "examine":
                examine(player, argument);
                break;
            case "inventory":
            case "@exits":
            case "@find":
            case "@owned":
            case "@contents":
            case "@entrances":
                listObjects(player, match.command(), argument);
                break;
            case "@set":
            case "@propset":
                changeProperty(player, rawArgument, match.command().equals("@propset"), null);
                break;
            case "@describe":
                changeProperty(player, rawArgument, false, "/_/de");
                break;
            case "@rdescribe":
                changeProperty(player, rawArgument, false, "/_/rde");
                break;
            case "@success":
                changeProperty(player, rawArgument, false, "/_/sc");
                break;
            case "@osuccess":
                changeProperty(player, rawArgument, false, "/_/osc");
                break;
            case "@fail":
                changeProperty(player, rawArgument, false, "/_/fl");
                break;
            case "@ofail":
                changeProperty(player, rawArgument, false, "/_/ofl");
                break;
            case "@drop":
                changeProperty(player, rawArgument, false, "/_/dr");
                break;
            case "@odrop":
                changeProperty(player, rawArgument, false, "/_/odr");
                break;
            case "@action":
            case "@create":
            case "@dig":
            case "@open":
            case "@link":
            case "@unlink":
            case "@teleport":
            case "@attach":
            case "@name":
            case "@chown":
                build(player, match.command(), argument);
                break;
            case "@program":
                program(player, argument);
                break;
            case "@capability":
                capability(player, argument);
                break;
            case "@register":
                register(player, argument);
                break;
            case "quit":
                player.sendLine("Goodbye!");
                return false;
            default:
                player.sendLine("Unknown command. Type help for commands.");
        }
        return true;
    }

    private void home(Player player, String argument) throws IOException {
        if (!argument.isEmpty()) {
            player.sendLine("Use home without arguments.");
            return;
        }
        try {
            World.HomeMove move = world.goHome(player.actor);
            messaging.home(player.actor, move);
            showRoom(player);
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to go home: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to go home", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to go home; see server log.");
        }
    }

    private void speak(Player player, String command, String text) throws IOException {
        if (text.isEmpty()) {
            player.sendLine(command.equals("say") ? "Say what?" : "Pose what?");
            return;
        }
        try {
            messaging.room(player.actor, name -> command.equals("say")
                    ? new MessagingService.Text("You say, \"" + text + "\"", name + " says, \"" + text + "\"")
                    : new MessagingService.Text("You " + text, name + " " + text));
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to send message: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to send room message", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to send message; see server log.");
        }
    }

    private void build(Player player, String command, String argument) throws IOException {
        try {
            player.sendLine(safeText(world.build(player.actor, command, argument)));
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to build: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to execute building command", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to execute building command; see server log.");
        }
    }

    private void changeProperty(Player player, String argument, boolean typed, String messagePath) throws IOException {
        int equals = argument.indexOf('=');
        boolean flag = messagePath == null && !typed && equals >= 0 && argument.indexOf(':', equals + 1) < 0;
        try {
            if (flag) {
                FlagCommand command = FlagCommand.parse(argument);
                if (command.flag() == FlagCommand.Flag.WIZARD) {
                    synchronized (wizardStatusLock) {
                        String result = world.changeFlag(player.actor, command);
                        refreshWizardStatuses();
                        player.sendLine(safeText(result));
                    }
                } else {
                    player.sendLine(safeText(world.changeFlag(player.actor, command)));
                }
            } else {
                PropertyCommand command = messagePath == null
                        ? PropertyCommand.parse(argument, typed)
                        : PropertyCommand.parseMessage(argument, messagePath);
                player.sendLine(safeText(world.changeProperty(player.actor, command)));
            }
        } catch (IllegalArgumentException e) {
            player.sendLine((flag ? "Invalid flag: " : "Invalid property: ") + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to change property", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to change property; see server log.");
        }
    }

    private void connect(Player player, String argument) throws IOException {
        if (player.actor != null) {
            player.sendLine("Already connected; quit before selecting another persona.");
            return;
        }
        int separator = argument.lastIndexOf(' ');
        if (separator <= 0 || argument.substring(0, separator).trim().isEmpty()) {
            player.sendLine("Usage: connect <persona> <password>");
            return;
        }
        String name = argument.substring(0, separator).trim();
        try {
            Optional<UUID> actor = world.authenticate(name, argument.substring(separator + 1), player.address);
            if (actor.isEmpty()) {
                player.sendLine("Invalid persona or password.");
                return;
            }
            synchronized (wizardStatusLock) {
                player.actor = actor.get();
                synchronized (editors) {
                    personaConnections.merge(player.actor, 1, Integer::sum);
                }
                messaging.register(player.actor, player.output);
                refreshWizardStatus(player.actor);
            }
            showRoom(player);
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to authenticate", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to authenticate; see server log.");
        }
    }

    private void refreshWizardStatuses() {
        for (UUID persona : messaging.connectedPersonas()) {
            refreshWizardStatus(persona);
        }
    }

    private void refreshWizardStatus(UUID persona) {
        try {
            messaging.wizardStatus(persona, world.isWizard(persona));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to refresh wizard alert eligibility", e);
            criticalAlerts.databaseFailure();
        }
    }

    private void program(Player player, String argument) throws IOException {
        int space = argument.indexOf(' ');
        String option = (space < 0 ? argument : argument.substring(0, space)).toLowerCase(Locale.ROOT);
        String body = space < 0 ? "" : argument.substring(space + 1).trim();
        if (!option.startsWith("#")) {
            player.sendLine("Use @program #create, #edit, #resume, #language, #list, #versions, #show, #publish, #publish-delegated, #authority, #restore, or #drop.");
            return;
        }
        option = option.substring(1);
        try {
            if (option.equals("resume")) {
                if (!body.isEmpty()) {
                    throw new IllegalArgumentException("Use @program #resume.");
                }
                resumeEditor(player);
            } else if (option.equals("edit")) {
                if (body.isEmpty() || body.indexOf('=') >= 0) {
                    throw new IllegalArgumentException("Use @program #edit <script>.");
                }
                World.ScriptDraft draft = world.openScript(player.actor, body);
                synchronized (editors) {
                    if (editors.containsKey(player.actor)) {
                        throw new IllegalArgumentException("This persona already has an editor; use #resume if detached.");
                    }
                    EditorSession session = new EditorSession(new ScriptEditor(draft), player);
                    editors.put(player.actor, session);
                    player.editor = session;
                }
                player.sendLine("Editing " + safeText(draft.name()) + ". Use .h for help.");
            } else {
                int equals = body.indexOf('=');
                String target = (equals < 0 ? body : body.substring(0, equals)).trim();
                String value = equals < 0 ? "" : body.substring(equals + 1).trim();
                for (String line : world.scriptCommand(player.actor, option, target, value)) {
                    player.sendLine(safeText(line));
                }
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to use @program: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to operate on script", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to operate on script; see server log.");
        }
    }

    private void capability(Player player, String argument) throws IOException {
        int space = argument.indexOf(' ');
        String option = (space < 0 ? argument : argument.substring(0, space)).toLowerCase(Locale.ROOT);
        String body = space < 0 ? "" : argument.substring(space + 1).trim();
        if (!option.startsWith("#")) {
            player.sendLine("Use @capability #catalog, #grant, #revoke, #list, #check, #inspect, #object*, #prop*, #type*, #policy, #policydefault, #gatecreate, #gaterevoke, #gatelist, #requestname, #requestdefault, or #remotelook.");
            return;
        }

        int equals = body.indexOf('=');
        String principal = (equals < 0 ? body : body.substring(0, equals)).trim();
        String value = equals < 0 ? "" : body.substring(equals + 1).trim();
        try {
            for (String line : world.capabilityCommand(player.actor, option.substring(1), principal, value)) {
                player.sendLine(safeText(line));
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to use @capability: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to operate on capability grants", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to operate on capability grants; see server log.");
        }
    }

    private void register(Player player, String argument) throws IOException {
        try {
            for (String line : world.registrationCommand(player.actor, argument)) {
                player.sendLine(safeText(line));
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to use @register: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to manage registrations", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to manage registrations; see server log.");
        }
    }

    private void resumeEditor(Player player) throws SQLException, IOException {
        EditorSession session;
        synchronized (editors) {
            session = editors.get(player.actor);
            if (session == null) {
                throw new IllegalArgumentException("This persona has no editor to resume.");
            }
            if (session.attached != null) {
                throw new IllegalArgumentException("The editor is already attached to another connection.");
            }
        }
        world.openScript(player.actor, "#" + session.editor.script);
        synchronized (editors) {
            if (editors.get(player.actor) != session || session.attached != null) {
                throw new IllegalArgumentException("The editor is no longer available.");
            }
            session.attached = player;
            player.editor = session;
        }
        player.sendLine("Resumed editing " + safeText(session.editor.name) + ". Use .h for help.");
    }

    private void editorInput(Player player, TelnetConnection.InputLine line) throws IOException {
        if (line.truncated() || line.rejected()) {
            player.sendLine("Editor input rejected: line was truncated or contained unsupported characters.");
            return;
        }
        EditorSession session = player.editor;
        try {
            ScriptEditor.Result result = session.editor.input(line.text());
            for (String output : result.lines()) {
                player.sendLine(output);
            }
            if (result.action() == ScriptEditor.Action.SAVE || result.action() == ScriptEditor.Action.END) {
                world.saveScript(player.actor, session.editor.script, session.editor.language, session.editor.source());
                player.sendLine(result.action() == ScriptEditor.Action.SAVE ? "Draft saved." : "Draft saved; editor closed.");
            } else if (result.action() == ScriptEditor.Action.ABORT) {
                player.sendLine("Editor aborted; changes since the last save were discarded.");
            }
            if (result.action() == ScriptEditor.Action.END || result.action() == ScriptEditor.Action.ABORT) {
                synchronized (editors) {
                    editors.remove(player.actor, session);
                    player.editor = null;
                }
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Editor: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to save script draft", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to save draft; editor remains open. See server log.");
        }
    }

    private void disconnectEditor(Player player) {
        synchronized (editors) {
            int remaining = personaConnections.get(player.actor) - 1;
            EditorSession session = editors.get(player.actor);
            if (remaining == 0) {
                personaConnections.remove(player.actor);
                editors.remove(player.actor);
            } else {
                personaConnections.put(player.actor, remaining);
                if (session != null && session.attached == player) {
                    session.attached = null;
                }
            }
            player.editor = null;
        }
    }

    private void showRoom(Player player) throws IOException {
        showLook(player, "", null);
    }

    private void showLook(Player player, String target, World.LookCommand command) throws IOException {
        try {
            World.Look result = world.look(player.actor, target, command);
            if (result.type() == World.ObjectType.ROOM && !result.detail()) player.sendLine(safeText(result.name()));
            if (result.description() != null && !result.description().isEmpty()) {
                for (String line : result.description().split("\\r\\n|\\r|\\n", -1)) {
                    player.sendLine(safeText(line));
                }
            } else if (result.description() != null || result.type() != World.ObjectType.ROOM) {
                player.sendLine("You see nothing special.");
            }
            if (!result.contents().isEmpty()) {
                player.sendLine(result.type() == World.ObjectType.PERSONA ? "Carrying:" : "Contents:");
                for (String item : result.contents()) player.sendLine(safeText(item));
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to look: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to look", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to look; see server log.");
        }
    }

    private void listObjects(Player player, String command, String argument) throws IOException {
        try {
            for (String line : world.listObjects(player.actor, command, argument)) {
                player.sendLine(safeText(line));
            }
        } catch (IllegalArgumentException e) {
            player.sendLine("Unable to list objects: " + safeText(e.getMessage()));
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to list world objects", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to list objects; see server log.");
        }
    }

    private void examine(Player player, String argument) throws IOException {
        int separator = argument.indexOf('=');
        String target = (separator < 0 ? argument : argument.substring(0, separator)).trim();
        String pattern = separator < 0 ? "" : argument.substring(separator + 1).trim();
        try {
            for (String line : world.examine(player.actor, target, pattern)) {
                player.sendLine(safeText(line));
            }
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to examine experimental world object", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to examine object; see server log.");
        } catch (IllegalArgumentException e) {
            player.sendLine("Invalid property pattern: " + e.getMessage());
        }
    }

    private void move(Player player, String exit, TelnetConnection.InputLine input) throws IOException {
        if (!tryMove(player, exit, false, input)) {
            player.sendLine("No such exit here.");
        }
    }

    private boolean tryMove(Player player, String exit, boolean requireBuiltinOverride,
            TelnetConnection.InputLine input) throws IOException {
        try {
            Player.ScriptChannel channel = new Player.ScriptChannel(player, criticalAlerts);
            World.MoveOutcome outcome = world.move(player.actor, exit, requireBuiltinOverride,
                    new World.CommandInput(input.text(), input.truncated(), input.rejected()), channel);
            switch (outcome.result()) {
                case MOVED -> showRoom(player);
                case NOT_FOUND -> {
                    return false;
                }
                case AMBIGUOUS -> player.sendLine("More than one exit has that name.");
                case UNAVAILABLE -> player.sendLine("That exit has no supported destination.");
                case DENIED -> player.sendLine("The experimental policy denied that move.");
                case AUTHORITY_UNAVAILABLE -> player.sendLine(outcome.error());
                case SCRIPT -> {
                    sendScriptOutput(player, outcome.standard(), "");
                    sendScriptOutput(player, outcome.error(), "[script stderr] ");
                    if (outcome.standard().isEmpty() && outcome.error().isEmpty() && !channel.outputSent) {
                        player.sendLine("Script completed.");
                    }
                }
                case SCRIPT_ABORTED -> player.sendLine("Script aborted.");
                case SCRIPT_FAILED -> {
                    player.sendLine("Script failed; see server log.");
                    if (!outcome.error().isEmpty()) {
                        player.sendLine("Lua error details:");
                        sendScriptOutput(player, outcome.error(), "");
                    }
                }
                case SCRIPT_LIMIT -> {
                    player.sendLine("Script exceeded a resource limit; see server log.");
                    if (!outcome.error().isEmpty()) {
                        player.sendLine("Lua error details:");
                        sendScriptOutput(player, outcome.error(), "");
                    }
                }
                case SCRIPT_BUSY -> player.sendLine("The script execution limit is reached; try again later.");
                case SCRIPT_TIMEOUT -> player.sendLine("Script exceeded its wall-clock deadline; see server log.");
            }
            return true;
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Unable to move in experimental world", e);
            criticalAlerts.databaseFailure();
            player.sendLine("Unable to move; see server log.");
            return true;
        }
    }

    private static void sendScriptOutput(Player player, String text, String prefix) throws IOException {
        player.response.append(formatScriptOutput(text, prefix));
    }

    private static String formatScriptOutput(String text, String prefix) {
        if (text.isEmpty()) {
            return "";
        }
        StringBuilder formatted = new StringBuilder();
        String[] lines = text.split("\\r\\n|\\r|\\n", -1);
        int count = lines.length;
        if (lines[count - 1].isEmpty()) {
            count--;
        }
        for (int i = 0; i < count; i++) {
            formatted.append(prefix).append(lines[i].replaceAll("\\p{Cc}", "")).append("\r\n");
        }
        return formatted.toString();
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
        final Socket socket;
        final TelnetConnection connection;
        final ClientOutput output;
        final InetAddress address;
        final ResponseBuffer response = new ResponseBuffer(ClientOutput.MAX_QUEUED_CHARS);
        UUID actor;
        EditorSession editor;

        Player(Socket socket) throws IOException {
            this.socket = socket;
            this.address = socket.getInetAddress();
            this.connection = new TelnetConnection(socket.getInputStream(), socket.getOutputStream());
            this.output = new ClientOutput(connection, socket);
        }

        private static final class ScriptChannel implements World.ScriptInteraction {
            private final Player player;
            private final CriticalAlerts criticalAlerts;
            private boolean cancelled;
            private boolean reading;
            private volatile boolean outputSent;

            ScriptChannel(Player player, CriticalAlerts criticalAlerts) {
                this.player = player;
                this.criticalAlerts = criticalAlerts;
            }

            @Override
            public void databaseFailure() {
                criticalAlerts.databaseFailure();
            }

            @Override
            public void output(String text) throws IOException {
                String formatted = formatScriptOutput(text, "");
                if (!formatted.isEmpty()) {
                    String pending = player.response.take();
                    if (!pending.isEmpty()) player.output.response(pending, false);
                    player.output.response(formatted, false);
                    outputSent = true;
                }
            }

            @Override
            public World.ScriptInput readLine() throws IOException {
                synchronized (this) {
                    if (cancelled) return null;
                    reading = true;
                }
                try {
                    TelnetConnection.InputLine line = player.connection.readLine();
                    return line == null ? null : new World.ScriptInput(line.text(), line.truncated(), line.rejected());
                } finally {
                    synchronized (this) {
                        reading = false;
                    }
                }
            }

            @Override
            public void cancel() {
                boolean close;
                synchronized (this) {
                    cancelled = true;
                    close = reading;
                }
                if (close) {
                    try {
                        player.socket.close();
                    } catch (IOException e) {
                        LOG.log(Level.FINE, "Unable to cancel interactive input", e);
                    }
                }
            }
        }

        void sendLine(String text) throws IOException {
            response.append(text + "\r\n");
        }

        void flush(boolean finish) throws IOException {
            output.response(response.take(), finish);
        }
    }

    private static final class EditorSession {
        final ScriptEditor editor;
        Player attached;

        EditorSession(ScriptEditor editor, Player attached) {
            this.editor = editor;
            this.attached = attached;
        }
    }
}
