package app.twintaillauncher.mobius.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Yml {
    private static final Map<Object, Origin> ORIGINS = Collections.synchronizedMap(new IdentityHashMap<>());

    private Yml() { }

    public record Origin(String where, Map<String, String> keys) { }

    public static void remember(Object map, String file, int line, Map<String, Integer> keys) {
        Map<String, String> places = new java.util.HashMap<>();
        for (Map.Entry<String, Integer> e : keys.entrySet()) places.put(e.getKey(), file + ":" + e.getValue());
        ORIGINS.putIfAbsent(map, new Origin(file + ":" + line, places));
    }

    public static void inherit(Object copy, Object original) {
        Origin from = ORIGINS.get(original);
        if (from == null) return;
        Origin had = ORIGINS.get(copy);
        if (had == null) {
            ORIGINS.put(copy, new Origin(from.where(), new java.util.HashMap<>(from.keys())));
            return;
        }
        had.keys().putAll(from.keys());
    }

    public static String where(Object map) {
        Origin origin = ORIGINS.get(map);
        return origin == null ? "?" : origin.where();
    }

    public static String where(Object map, String key) {
        Origin origin = ORIGINS.get(map);
        if (origin == null) return "?";
        return origin.keys().getOrDefault(key, origin.where());
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Map<String, Object> node, String key) {
        Object v = node.get(key);
        if (v == null) return new LinkedHashMap<>();
        if (!(v instanceof Map)) throw new Config.ConfigException(where(node, key) + ": " + key + " must be a mapping");
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        if (v == null) return new LinkedHashMap<>();
        if (!(v instanceof Map)) throw new Config.ConfigException("expected a mapping, got " + v.getClass().getSimpleName() + " '" + v + "'");
        return (Map<String, Object>) v;
    }

    public static List<Object> list(Map<String, Object> node, String key) {
        Object v = node.get(key);
        if (v == null) return List.of();
        if (v instanceof List<?> l) return new ArrayList<>(l);
        throw new Config.ConfigException(where(node, key) + ": " + key + " must be a list");
    }

    public static List<String> stringList(Map<String, Object> node, String key) {
        List<String> out = new ArrayList<>();
        for (Object o : list(node, key)) out.add(String.valueOf(o));
        return out;
    }

    public static String string(Map<String, Object> node, String key, String fallback) {
        Object v = node.get(key);
        return v == null ? fallback : String.valueOf(v);
    }

    public static String required(Map<String, Object> node, String key, String what) {
        Object v = node.get(key);
        if (v == null) throw new Config.ConfigException(where(node) + ": " + what + " needs '" + key + "'");
        return String.valueOf(v);
    }

    public static boolean bool(Map<String, Object> node, String key, boolean fallback) {
        Object v = node.get(key);
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        String text = String.valueOf(v).trim();
        if (text.equals("true") || text.equals("false")) return Boolean.parseBoolean(text);
        throw new Config.ConfigException(where(node, key) + ": " + key + " must be true or false, got '" + v + "'");
    }

    public static int integer(Map<String, Object> node, String key, int fallback) {
        Object v = node.get(key);
        if (v == null) return fallback;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new Config.ConfigException(where(node, key) + ": " + key + " must be a whole number, got '" + v + "'");
        }
    }

    public static void allow(Map<String, Object> node, String what, java.util.Collection<String> allowed) {
        for (String key : node.keySet()) {
            if (!allowed.contains(key)) {
                throw new Config.ConfigException(where(node, key) + ": '" + key + "' is not a known key in " + what + " (known: " + String.join(", ", allowed) + ")");
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> over) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        inherit(out, base);
        inherit(out, over);
        for (Map.Entry<String, Object> e : over.entrySet()) {
            Object existing = out.get(e.getKey());
            if (e.getValue() == null) {
                out.remove(e.getKey());
            } else if (existing instanceof Map && e.getValue() instanceof Map) {
                out.put(e.getKey(), merge((Map<String, Object>) existing, (Map<String, Object>) e.getValue()));
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }
}
