package org.tinymire.mpi;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/** Per-invocation, server-supplied projection of an MPI invocation. */
public final class MpiEnvironment {
    public enum Status {
        AVAILABLE("available"), NOT_APPLICABLE("notApplicable"),
        UNAVAILABLE("unavailable"), WITHHELD("withheld");

        private final String text;

        Status(String text) {
            this.text = text;
        }
    }

    public record Value(Status status, String text) {
        public Value {
            Objects.requireNonNull(status, "status");
            if ((status == Status.AVAILABLE) != (text != null)) {
                throw new IllegalArgumentException("Only available context values have text.");
            }
        }

        public static Value available(String text) {
            return new Value(Status.AVAILABLE, Objects.requireNonNull(text, "text"));
        }

        public static Value absent(Status status) {
            return new Value(status, null);
        }
    }

    private static final Set<String> FIELDS = Set.of(
            "origin.kind", "origin.chain", "invocation.kind", "invocation.trigger",
            "invocation.caller", "initiator", "requester", "receiver", "location",
            "authority.principal", "authority.mode", "script", "script.owner",
            "script.revisionid", "process.id", "event", "command.line", "command.name",
            "command.arguments", "command.truncated", "command.rejected");
    private final Map<String, Value> values;
    private final Supplier<Value> principalResolver;
    private Value principal;

    public MpiEnvironment(Map<String, Value> values) {
        this(values, null);
    }

    public MpiEnvironment(Map<String, Value> values, Supplier<Value> principalResolver) {
        Map<String, Value> copy = new HashMap<>();
        values.forEach((name, value) -> {
            if (!FIELDS.contains(name)) throw new IllegalArgumentException("Unknown MPI context field: " + name);
            copy.put(name, Objects.requireNonNull(value, "value"));
        });
        this.values = Map.copyOf(copy);
        this.principalResolver = principalResolver;
    }

    String read(String field, String option) {
        String key = field.toLowerCase(Locale.ROOT);
        if (!FIELDS.contains(key)) throw new IllegalArgumentException("Unknown MPI context field: " + field);
        boolean status = option.equalsIgnoreCase("status");
        if (!status && !option.isEmpty()) throw new IllegalArgumentException("Unknown MPI context option: " + option);
        Value value;
        if (key.equals("authority.principal") && principalResolver != null) {
            if (principal == null) principal = Objects.requireNonNull(principalResolver.get(), "principal");
            value = principal;
        } else {
            value = values.getOrDefault(key, Value.absent(Status.UNAVAILABLE));
        }
        if (status) return value.status().text;
        return value.status() == Status.AVAILABLE ? value.text() : "";
    }

    public boolean principalVisible() {
        return principal != null && principal.status() == Status.AVAILABLE;
    }
}
