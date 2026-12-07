package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class PronounService {
    static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_ENTRIES = 512;
    private static final List<String> BUILTIN_DEFAULTS = List.of(
            "male,m,man,boy,boi,masculine,masc,stallion,buck,bull,todd,tod::he,him,his,his,himself",
            "female,f,woman,girl,feminine,fem,femme,mare,doe,cow,vixen::she,her,her,hers,herself",
            "neuter,neutral,n,it,thing,object,inanimate,none::it,it,its,its,itself",
            "herm,hermaphrodite,shi,hir,shi/hir::shi,hir,hir,hirs,hirself",
            "they,nonbinary,non-binary,nb,enby,both,androgynous,androgyne,genderqueer,fluid,genderfluid,agender,bigender,pangender,intersex,either,other,unspecified::they,them,their,theirs,themself",
            "plural,they/them (plural),they/them,group,swarm,hive,collective::they,them,their,theirs,themselves",
            "spivak,e,ey,e/em,ey/em::ey,em,eir,eirs,emself",
            "xe,xem,xe/xem,ze,zir,ze/zir::xe,xem,xyr,xyrs,xemself",
            "ze/hir,sie::ze,hir,hir,hirs,hirself",
            "fae,faer,fae/faer::fae,faer,faer,faers,faerself",
            "thon,thons::thon,thon,thons,thons,thonself",
            "*::they,them,their,theirs,themself");

    static final class Limit extends IllegalArgumentException { }

    private record Value(String type, String text, long bytes) { }
    private record Defaults(Map<String, List<String>> aliases, List<String> fallback) { }
    private record Snapshot(String name, Map<String, Value> properties, Defaults defaults) { }

    private PronounService() { }

    static String resolve(Connection connection, UUID target, boolean substitution, String input) throws SQLException {
        checkSize(input);
        Snapshot snapshot = snapshot(connection, target);
        String result = substitution ? substitute(snapshot, input) : pronoun(snapshot, input);
        checkSize(result);
        return result;
    }

    static boolean usesObjectName(String text) {
        for (int i = 0; i + 1 < text.length(); i++) {
            if (text.charAt(i) == '%') {
                char code = text.charAt(++i);
                if (code == 'n' || code == 'N') return true;
            }
        }
        return false;
    }

    private static Snapshot snapshot(Connection connection, UUID target) throws SQLException {
        String name;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT name FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new ScriptPermissionException("Property access denied.");
                name = rows.getString(1);
            }
        }
        checkSize(name);
        Map<String, Value> properties = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT lower(prop_path), prop_type::text,
                       CASE WHEN octet_length(prop_text) <= ? THEN prop_text END,
                       octet_length(prop_text)
                FROM object_properties WHERE object_id=?
                  AND lower(prop_path) IN ('/gender', '/sex', '/%s', '/%o', '/%p', '/%a', '/%r')
                """)) {
            query.setInt(1, MAX_BYTES);
            query.setObject(2, target);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    properties.put(rows.getString(1), new Value(rows.getString(2), rows.getString(3), rows.getLong(4)));
                }
            }
        }
        return new Snapshot(name, properties, defaults(connection));
    }

    private static Defaults defaults(Connection connection) throws SQLException {
        UUID global;
        boolean present;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT w.global_room_id, p.prop_type::text,
                       CASE WHEN p.prop_type='ARRAY' THEN octet_length(p.prop_json::text) END
                FROM world_settings w LEFT JOIN object_properties p
                  ON p.object_id=w.global_room_id AND lower(p.prop_path)='/_pronoun_defaults'
                """); ResultSet rows = query.executeQuery()) {
            if (!rows.next() || rows.getObject(1, UUID.class) == null) {
                throw new SQLException("Global environment is unavailable.");
            }
            global = rows.getObject(1, UUID.class);
            String type = rows.getString(2);
            present = type != null;
            if (present && !type.equals("ARRAY")) throw new IllegalArgumentException("Invalid pronoun defaults.");
            if (present && rows.getLong(3) > MAX_BYTES) throw new Limit();
        }
        if (!present) return parseDefaults(BUILTIN_DEFAULTS);
        List<String> lines = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT jsonb_typeof(entry), entry #>> '{}'
                FROM object_properties p CROSS JOIN LATERAL jsonb_array_elements(p.prop_json) AS entry
                WHERE p.object_id=? AND lower(p.prop_path)='/_pronoun_defaults'
                """)) {
            query.setObject(1, global);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (lines.size() >= MAX_ENTRIES) throw new Limit();
                    if (!"string".equals(rows.getString(1))) throw new IllegalArgumentException("Invalid pronoun defaults.");
                    lines.add(rows.getString(2));
                }
            }
        }
        return parseDefaults(lines);
    }

    private static Defaults parseDefaults(List<String> lines) {
        Map<String, List<String>> aliases = new HashMap<>();
        List<String> fallback = null;
        for (String line : lines) {
            int delimiter = line.indexOf("::");
            if (delimiter < 0 || line.indexOf("::", delimiter + 2) >= 0) {
                throw new IllegalArgumentException("Invalid pronoun defaults.");
            }
            String[] names = line.substring(0, delimiter).split(",", -1);
            String[] forms = line.substring(delimiter + 2).split(",", -1);
            if (forms.length != 5) throw new IllegalArgumentException("Invalid pronoun defaults.");
            List<String> values = new ArrayList<>(5);
            for (String form : forms) {
                String value = form.strip();
                if (value.isEmpty()) throw new IllegalArgumentException("Invalid pronoun defaults.");
                values.add(value);
            }
            List<String> immutable = List.copyOf(values);
            for (String name : names) {
                String key = name.strip().toLowerCase(Locale.ROOT);
                if (key.isEmpty()) throw new IllegalArgumentException("Invalid pronoun defaults.");
                if (key.equals("*")) {
                    if (names.length != 1 || fallback != null) throw new IllegalArgumentException("Invalid pronoun defaults.");
                    fallback = immutable;
                } else if (aliases.putIfAbsent(key, immutable) != null) {
                    throw new IllegalArgumentException("Invalid pronoun defaults.");
                }
            }
        }
        if (fallback == null) throw new IllegalArgumentException("Missing pronoun fallback.");
        return new Defaults(Map.copyOf(aliases), fallback);
    }

    private static String pronoun(Snapshot snapshot, String type) {
        if (type.isEmpty()) throw new IllegalArgumentException("Invalid pronoun type.");
        boolean capitalized = Character.isUpperCase(type.codePointAt(0));
        String key = type.toLowerCase(Locale.ROOT);
        int index = switch (key) {
            case "s", "subjective" -> 0;
            case "o", "objective" -> 1;
            case "p", "possessive" -> 2;
            case "a", "absolute possessive", "absolute_possessive", "absolute-possessive" -> 3;
            case "r", "reflexive" -> 4;
            default -> throw new IllegalArgumentException("Invalid pronoun type.");
        };
        String override = string(snapshot.properties(), "/%" + "sopar".charAt(index));
        String value;
        if (override != null) {
            value = override;
        } else {
            String gender = string(snapshot.properties(), "/gender");
            if (gender == null || gender.isBlank()) gender = string(snapshot.properties(), "/sex");
            String normalized = gender == null ? "" : gender.strip().toLowerCase(Locale.ROOT);
            value = snapshot.defaults().aliases().getOrDefault(normalized, snapshot.defaults().fallback()).get(index);
        }
        return capitalized ? capitalize(value) : value;
    }

    private static String string(Map<String, Value> properties, String path) {
        Value value = properties.get(path);
        if (value == null) return null;
        if (!value.type().equals("STRING")) throw new IllegalArgumentException("Invalid pronoun property.");
        if (value.bytes() > MAX_BYTES) throw new Limit();
        return value.text();
    }

    private static String substitute(Snapshot snapshot, String text) {
        StringBuilder result = new StringBuilder();
        String[] resolved = new String[10];
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '%' && i + 1 < text.length()) {
                char code = text.charAt(++i);
                if (code == '%') append(result, "%");
                else if (code == 'n') append(result, snapshot.name());
                else if (code == 'N') append(result, capitalize(snapshot.name()));
                else if ("sSoOpPaArR".indexOf(code) >= 0) {
                    int index = "sSoOpPaArR".indexOf(code);
                    if (resolved[index] == null) resolved[index] = pronoun(snapshot, String.valueOf(code));
                    append(result, resolved[index]);
                }
                else append(result, "%" + code);
            } else {
                if (result.length() >= MAX_BYTES) throw new Limit();
                result.append(current);
            }
        }
        return result.toString();
    }

    private static void append(StringBuilder result, String value) {
        if (value.length() > MAX_BYTES - result.length()) throw new Limit();
        result.append(value);
    }

    private static String capitalize(String value) {
        if (value.isEmpty()) return value;
        int end = Character.charCount(value.codePointAt(0));
        return value.substring(0, end).toUpperCase(Locale.ROOT) + value.substring(end);
    }

    private static void checkSize(String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new Limit();
    }
}
