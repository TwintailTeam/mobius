package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import com.google.protobuf.Descriptors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Schema {
    public static final Set<String> TOP = Set.of("extends", "templates");
    public static final Set<String> VALUE_KEYS = Set.of("from", "const", "join", "sum", "when", "else", "map", "replace", "extract");
    public static final Set<String> VALUE_STARTS = Set.of("from", "const", "join", "sum");
    public static final Set<String> LIST_KEYS = Set.of("each", "expand", "filter", "when", "items");
    private static final Set<String> STATIC_ALWAYS = Set.of("display_name");
    private static final Pattern STATIC_ROOT = Pattern.compile("@static\\.([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*)");
    private static final Map<Map<String, Object>, Set<String>> STATIC_ROOTS = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private Schema() { }

    public static Map<String, Object> load(Config config, String file, Map<String, Object> repository) {
        if (!config.exists(file)) throw new Config.ConfigException("no schema at " + file);
        Map<String, Object> schema = resolve(config, file, new ArrayList<>());
        Descriptors.Descriptor root = Encoder.descriptorFor(Yml.string(repository, "message", "TwintailManifest"));
        message(root, schema, true);
        Set<String> roots = new LinkedHashSet<>(STATIC_ALWAYS);
        collect(schema, roots);
        STATIC_ROOTS.put(schema, roots);
        return schema;
    }

    private static Map<String, Object> resolve(Config config, String file, List<String> chain) {
        if (chain.contains(file)) throw new Config.ConfigException(file + ": extends loops back on itself (" + String.join(" -> ", chain) + ")");
        chain.add(file);
        Map<String, Object> own = config.read(file);
        String base = Yml.string(own, "extends", null);
        if (base == null) return own;
        String baseFile = "schemas/" + base + (base.endsWith(".yml") ? "" : ".yml");
        if (!config.exists(baseFile)) throw new Config.ConfigException(Yml.where(own, "extends") + ": no schema " + baseFile + " to extend");
        Map<String, Object> merged = Yml.merge(resolve(config, baseFile, chain), own);
        merged.remove("extends");
        return merged;
    }

    public static boolean isValue(Map<?, ?> node) {
        for (String key : VALUE_STARTS) if (node.containsKey(key)) return true;
        return false;
    }

    private static void message(Descriptors.Descriptor type, Map<String, Object> node, boolean top) {
        for (Map.Entry<String, Object> e : node.entrySet()) {
            String key = e.getKey();
            if (top && TOP.contains(key)) continue;
            if (key.equals("when") || e.getValue() == null) continue;
            Descriptors.FieldDescriptor fd = type.findFieldByName(key);
            if (fd == null) throw new Config.ConfigException(Yml.where(node, key) + ": " + type.getName() + " has no field '" + key + "' (fields: " + fields(type) + ")");
            field(fd, e.getValue(), node, key);
        }
    }

    @SuppressWarnings("unchecked")
    private static void field(Descriptors.FieldDescriptor fd, Object spec, Map<String, Object> parent, String key) {
        boolean isMessage = fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE;
        if (spec instanceof List) throw new Config.ConfigException(Yml.where(parent, key) + ": " + key + " takes a value, a { from: } block" + (isMessage ? " or a block of fields" : "") + ", not a list (use const: for a fixed list)");
        if (!(spec instanceof Map<?, ?> raw)) return;
        Map<String, Object> m = (Map<String, Object>) raw;
        if (isValue(m)) {
            Yml.allow(m, key, VALUE_KEYS);
            return;
        }
        if (!isMessage) throw new Config.ConfigException(Yml.where(parent, key) + ": " + key + " is a " + fd.getType().name().toLowerCase() + ", so its block needs from:, const:, join: or sum:");
        if (!fd.isRepeated()) {
            message(fd.getMessageType(), m, false);
            return;
        }
        if (m.containsKey("items")) {
            for (String k : m.keySet()) {
                if (!k.equals("items") && !k.equals("when")) throw new Config.ConfigException(Yml.where(m, k) + ": a list with items: takes only when: next to it, '" + k + "' belongs inside an item");
            }
            for (Object item : Yml.list(m, "items")) message(fd.getMessageType(), Yml.asMap(item), false);
            return;
        }
        if (!m.containsKey("each")) throw new Config.ConfigException(Yml.where(parent, key) + ": " + key + " is a list of " + fd.getMessageType().getName() + ", so it needs each:, items:, or a value");
        if (m.containsKey("expand") && !m.containsKey("each")) throw new Config.ConfigException(Yml.where(m, "expand") + ": expand: only works next to each:");
        Map<String, Object> fields = new LinkedHashMap<>(m);
        for (String k : LIST_KEYS) fields.remove(k);
        Yml.inherit(fields, m);
        message(fd.getMessageType(), fields, false);
    }

    private static String fields(Descriptors.Descriptor type) {
        List<String> names = new ArrayList<>();
        for (Descriptors.FieldDescriptor f : type.getFields()) names.add(f.getName());
        return String.join(", ", names);
    }

    @SuppressWarnings("unchecked")
    private static void collect(Object node, Set<String> roots) {
        switch (node) {
            case String s -> {
                Matcher m = STATIC_ROOT.matcher(s);
                while (m.find()) roots.add(m.group(1));
            }
            case Map<?, ?> map -> {
                for (Object v : ((Map<String, Object>) map).values()) collect(v, roots);
            }
            case List<?> list -> {
                for (Object v : list) collect(v, roots);
            }
            case null, default -> { }
        }
    }

    public static void checkStatics(Map<String, Object> statics, Map<String, Object> schema) {
        check(statics, "", STATIC_ROOTS.getOrDefault(schema, Set.of()));
    }

    @SuppressWarnings("unchecked")
    private static void check(Map<String, Object> node, String prefix, Set<String> used) {
        for (Map.Entry<String, Object> e : node.entrySet()) {
            String path = prefix + e.getKey();
            boolean whole = false;
            boolean inside = false;
            for (String ref : used) {
                if (ref.equals(path) || path.startsWith(ref + ".")) whole = true;
                if (ref.startsWith(path + ".")) inside = true;
            }
            if (whole) continue;
            if (inside && e.getValue() instanceof Map<?, ?> child) {
                check((Map<String, Object>) child, path + ".", used);
                continue;
            }
            List<String> near = new ArrayList<>();
            for (String ref : used) {
                String parent = prefix.isEmpty() ? "" : prefix.substring(0, prefix.length() - 1);
                if (prefix.isEmpty() ? !ref.contains(".") : ref.startsWith(parent + ".") && ref.indexOf('.', parent.length() + 1) < 0) near.add(ref);
            }
            throw new Config.ConfigException(Yml.where(node, e.getKey()) + ": '" + path + "' is not read by the schema, so it would be ignored" + (near.isEmpty() ? "" : " (read here: " + String.join(", ", near) + ")"));
        }
    }
}
