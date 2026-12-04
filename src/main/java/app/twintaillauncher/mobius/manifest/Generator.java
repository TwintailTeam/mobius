package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.lang.Expr;
import app.twintaillauncher.mobius.lang.Parser;
import app.twintaillauncher.mobius.net.Provider;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Generator {
    private static final Set<String> SKIP = Set.of("when", "each", "expand", "filter", "items", "extends", "templates");
    private static final Pattern LOCATED = Pattern.compile("^\\S+\\.yml:\\d+: .*", Pattern.DOTALL);

    private final Provider provider;

    public Generator(Provider provider) {
        this.provider = provider;
    }

    public DynamicMessage render(Descriptors.Descriptor root, Provider.Entry game) {
        return message(root, provider.schema(), new Ctx(game, game.primaryId(), null, null, null, null));
    }

    private DynamicMessage message(Descriptors.Descriptor type, Map<String, Object> node, Ctx ctx) {
        DynamicMessage.Builder out = DynamicMessage.newBuilder(type);
        for (Map.Entry<String, Object> e : node.entrySet()) {
            String key = e.getKey();
            if (SKIP.contains(key) || e.getValue() == null) continue;
            Descriptors.FieldDescriptor fd = type.findFieldByName(key);
            if (fd == null) throw new Config.ConfigException(Yml.where(node, key) + ": " + type.getName() + " has no field '" + key + "'");
            Descriptors.OneofDescriptor oneof = fd.getRealContainingOneof();
            if (oneof != null && out.hasOneof(oneof)) continue;
            try {
                bind(out, fd, e.getValue(), ctx);
            } catch (Config.ConfigException | IllegalArgumentException | IllegalStateException ex) {
                String message = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                if (LOCATED.matcher(message).matches()) throw ex;
                String from = e.getValue() instanceof String s ? " (\"" + s + "\")" : "";
                throw new Config.ConfigException(Yml.where(node, key) + ": " + key + from + ": " + message, ex);
            }
        }
        fillOptional(out, type);
        return out.build();
    }

    @SuppressWarnings("unchecked")
    private void bind(DynamicMessage.Builder out, Descriptors.FieldDescriptor fd, Object spec, Ctx ctx) {
        boolean isMessage = fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE;
        if (spec instanceof Map<?, ?> raw && isMessage && !Schema.isValue(raw)) {
            Map<String, Object> node = (Map<String, Object>) raw;
            if (fd.isRepeated()) {
                list(out, fd, node, ctx);
                return;
            }
            if (!when(node.get("when"), ctx)) return;
            DynamicMessage built = message(fd.getMessageType(), node, ctx);
            if (!built.getAllFields().isEmpty()) out.setField(fd, built);
            return;
        }
        List<JsonElement> values = resolve(spec, ctx);
        if (values == null) return;
        if (fd.isRepeated()) {
            for (JsonElement v : flat(values)) out.addRepeatedField(fd, convert(fd, v));
            return;
        }
        if (values.isEmpty()) {
            if (isMessage) out.setField(fd, structural(fd.getMessageType(), new JsonObject()));
            return;
        }
        out.setField(fd, convert(fd, values.getFirst()));
    }

    private void list(DynamicMessage.Builder out, Descriptors.FieldDescriptor fd, Map<String, Object> node, Ctx ctx) {
        if (!when(node.get("when"), ctx)) return;
        Descriptors.Descriptor type = fd.getMessageType();
        if (node.containsKey("items")) {
            for (Object item : Yml.list(node, "items")) {
                Map<String, Object> element = Yml.asMap(item);
                if (!when(element.get("when"), ctx)) continue;
                out.addRepeatedField(fd, message(type, element, ctx));
            }
            return;
        }
        for (Ctx element : iterate(node, ctx)) {
            if (!when(node.get("filter"), element)) continue;
            out.addRepeatedField(fd, message(type, node, element));
        }
    }

    private List<Ctx> iterate(Map<String, Object> node, Ctx ctx) {
        List<Ctx> out = new ArrayList<>();
        Expr.Value each = expr(String.valueOf(node.get("each")), ctx);
        if (each instanceof Expr.Path(var head, var context, var steps) && context && head.equals("servers") && steps.isEmpty()) {
            for (Provider.Server server : ctx.game.servers()) out.add(new Ctx(ctx.game, server.id(), server, null, null, null));
            return out;
        }
        Object expand = node.get("expand");
        if (expand != null) {
            for (JsonElement outer : flat(Eval.values(each, ctx))) {
                Ctx scope = ctx.at(outer, null, outer);
                for (Map.Entry<String, JsonElement> inner : keyed(expr(String.valueOf(expand), scope), scope)) {
                    out.add(ctx.at(inner.getValue(), inner.getKey(), outer));
                }
            }
            return out;
        }
        for (Map.Entry<String, JsonElement> entry : keyed(each, ctx)) out.add(ctx.at(entry.getValue(), entry.getKey(), ctx.current));
        return out;
    }

    private static List<Map.Entry<String, JsonElement>> keyed(Expr.Value value, Ctx ctx) {
        List<Map.Entry<String, JsonElement>> out = new ArrayList<>();
        if (value instanceof Expr.Path p && p.endsWithAll()) {
            List<JsonElement> parents = Eval.values(p.withoutLast(), ctx);
            if (!parents.isEmpty() && parents.getFirst().isJsonObject()) {
                List<Map.Entry<String, JsonElement>> entries = new ArrayList<>(parents.getFirst().getAsJsonObject().entrySet());
                entries.sort(Map.Entry.comparingByKey());
                for (Map.Entry<String, JsonElement> e : entries) {
                    if (!e.getValue().isJsonNull()) out.add(new AbstractMap.SimpleEntry<>(e.getKey(), e.getValue()));
                }
                return out;
            }
        }
        for (JsonElement e : flat(Eval.values(value, ctx))) out.add(new AbstractMap.SimpleEntry<>(null, e));
        return out;
    }

    private static List<JsonElement> flat(List<JsonElement> values) {
        if (values.size() != 1 || !values.getFirst().isJsonArray()) return values;
        List<JsonElement> out = new ArrayList<>();
        for (JsonElement e : values.getFirst().getAsJsonArray()) out.add(e);
        return out;
    }

    private boolean when(Object condition, Ctx ctx) {
        if (condition == null) return true;
        if (condition instanceof List<?> all) {
            for (Object c : all) if (!when(c, ctx)) return false;
            return true;
        }
        String expand = Parser.expand(String.valueOf(condition), ctx.game.vars());
        assert expand != null;
        return Eval.test(Parser.condition(expand), ctx);
    }

    private Expr.Value expr(String text, Ctx ctx) {
        String expand = Parser.expand(text, ctx.game.vars());
        assert expand != null;
        return Parser.value(expand);
    }

    @SuppressWarnings("unchecked")
    private List<JsonElement> resolve(Object spec, Ctx ctx) {
        if (spec instanceof String s) return Eval.values(expr(s, ctx), ctx);
        if (spec instanceof Number || spec instanceof Boolean) return List.of(Eval.json(spec));
        if (!(spec instanceof Map<?, ?> raw)) throw new Config.ConfigException("cannot read '" + spec + "' as a value");
        Map<String, Object> node = (Map<String, Object>) raw;
        if (!when(node.get("when"), ctx)) return node.containsKey("else") ? List.of(constant(node.get("else"), ctx)) : null;

        List<JsonElement> found;
        if (node.containsKey("const")) {
            JsonElement c = constant(node.get("const"), ctx);
            found = c.isJsonArray() ? flat(List.of(c)) : List.of(c);
        } else if (node.containsKey("join")) {
            String join = Parser.expand(String.valueOf(node.get("join")), ctx.game.vars());
            assert join != null;
            String joined = Eval.join(Parser.template(join), ctx);
            found = joined == null ? List.of() : List.of(new JsonPrimitive(joined));
        } else if (node.containsKey("sum")) {
            found = sum(flat(Eval.values(expr(String.valueOf(node.get("sum")), ctx), ctx)));
        } else {
            found = Eval.values(expr(String.valueOf(node.get("from")), ctx), ctx);
        }
        if (found.isEmpty()) return node.containsKey("else") ? List.of(constant(node.get("else"), ctx)) : List.of();

        List<JsonElement> out = new ArrayList<>();
        for (JsonElement value : found) out.add(transform(value, node, ctx));
        return out;
    }

    private static List<JsonElement> sum(List<JsonElement> values) {
        if (values.isEmpty()) return List.of();
        long total = 0;
        for (JsonElement e : values) {
            if (e.isJsonPrimitive() && !e.getAsString().isBlank()) total += Long.parseLong(e.getAsString().trim());
        }
        return List.of(new JsonPrimitive(Long.toString(total)));
    }

    private static JsonElement constant(Object value, Ctx ctx) {
        return Eval.json(Parser.deep(value, ctx.game.vars()));
    }

    private JsonElement transform(JsonElement value, Map<String, Object> node, Ctx ctx) {
        if (!value.isJsonPrimitive()) return value;
        String text = value.getAsString();
        boolean changed = false;
        Map<String, Object> replace = Yml.map(node, "replace");
        for (Map.Entry<String, Object> rule : replace.entrySet()) {
            String regex = Parser.expand(rule.getKey(), ctx.game.vars());
            String with = Parser.expand(rule.getValue() == null ? "" : String.valueOf(rule.getValue()), ctx.game.vars());
            assert regex != null;
            text = Pattern.compile(regex).matcher(text).replaceAll(with);
            changed = true;
        }
        Object extract = node.get("extract");
        if (extract != null) {
            String regex;
            String as = null;
            if (extract instanceof Map<?, ?> rule) {
                Map<String, Object> r = Yml.asMap(rule);
                Yml.allow(r, "extract", List.of("regex", "as"));
                regex = Yml.required(r, "regex", "extract");
                as = Yml.string(r, "as", null);
            } else {
                regex = String.valueOf(extract);
            }
            text = extract(Parser.expand(regex, ctx.game.vars()), as == null ? null : Parser.expand(as, ctx.game.vars()), text);
            changed = true;
        }
        JsonElement out = changed ? new JsonPrimitive(text) : value;
        Map<String, Object> mapping = Yml.map(node, "map");
        if (!mapping.isEmpty()) {
            for (Map.Entry<String, Object> m : mapping.entrySet()) {
                if (String.valueOf(m.getKey()).equals(text)) return constant(m.getValue(), ctx);
            }
            if (node.containsKey("else")) return constant(node.get("else"), ctx);
        }
        return out;
    }

    public static String extract(String regex, String as, String text) {
        Matcher m = Pattern.compile(regex).matcher(text);
        if (!m.find()) return "";
        if (as == null) return m.groupCount() >= 1 && m.group(1) != null ? m.group(1) : m.group();
        String out = as;
        for (int i = m.groupCount(); i >= 0; i--) out = out.replace("$" + i, m.group(i) == null ? "" : m.group(i));
        return out;
    }

    private static Object convert(Descriptors.FieldDescriptor fd, JsonElement value) {
        switch (fd.getJavaType()) {
            case MESSAGE -> {
                if (!value.isJsonObject()) throw new Config.ConfigException(fd.getName() + " needs an object for " + fd.getMessageType().getName() + ", got " + value);
                return structural(fd.getMessageType(), value.getAsJsonObject());
            }
            case ENUM -> {
                String name = scalar(fd, value);
                Descriptors.EnumValueDescriptor constant = fd.getEnumType().findValueByName(name);
                if (constant == null) {
                    List<String> known = new ArrayList<>();
                    for (Descriptors.EnumValueDescriptor v : fd.getEnumType().getValues()) known.add(v.getName());
                    throw new Config.ConfigException("'" + name + "' is not a " + fd.getEnumType().getName() + " (values: " + String.join(", ", known) + ")");
                }
                return constant;
            }
            case STRING -> {
                return scalar(fd, value);
            }
            case BOOLEAN -> {
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) return value.getAsBoolean();
                String text = scalar(fd, value).trim();
                if (text.equals("true") || text.equals("1")) return true;
                if (text.equals("false") || text.equals("0") || text.isEmpty()) return false;
                throw new Config.ConfigException(fd.getName() + " is a bool, got '" + text + "'");
            }
            case INT -> {
                String text = scalar(fd, value).trim();
                if (text.isEmpty()) return 0;
                boolean unsigned = fd.getType() == Descriptors.FieldDescriptor.Type.UINT32 || fd.getType() == Descriptors.FieldDescriptor.Type.FIXED32;
                return unsigned ? Integer.parseUnsignedInt(text) : Integer.parseInt(text);
            }
            case LONG -> {
                String text = scalar(fd, value).trim();
                if (text.isEmpty()) return 0L;
                boolean unsigned = fd.getType() == Descriptors.FieldDescriptor.Type.UINT64 || fd.getType() == Descriptors.FieldDescriptor.Type.FIXED64;
                return unsigned ? Long.parseUnsignedLong(text) : Long.parseLong(text);
            }
            case FLOAT -> {
                return Float.parseFloat(scalar(fd, value).trim());
            }
            case DOUBLE -> {
                return Double.parseDouble(scalar(fd, value).trim());
            }
            case BYTE_STRING -> {
                return ByteString.copyFrom(Base64.getDecoder().decode(scalar(fd, value).trim()));
            }
        }
        throw new Config.ConfigException("cannot write into " + fd.getFullName());
    }

    private static String scalar(Descriptors.FieldDescriptor fd, JsonElement value) {
        if (!value.isJsonPrimitive()) throw new Config.ConfigException(fd.getName() + " takes a single value, got " + value);
        return value.getAsString();
    }

    public static DynamicMessage structural(Descriptors.Descriptor type, JsonObject json) {
        DynamicMessage.Builder out = DynamicMessage.newBuilder(type);
        for (Map.Entry<String, JsonElement> e : json.entrySet()) {
            if (e.getValue().isJsonNull()) continue;
            Descriptors.FieldDescriptor fd = type.findFieldByName(e.getKey());
            if (fd == null) {
                List<String> names = new ArrayList<>();
                for (Descriptors.FieldDescriptor f : type.getFields()) names.add(f.getName());
                throw new Config.ConfigException(type.getName() + " has no field '" + e.getKey() + "' (fields: " + String.join(", ", names) + ")");
            }
            if (fd.isRepeated()) {
                for (JsonElement item : flat(List.of(e.getValue()))) out.addRepeatedField(fd, convert(fd, item));
            } else {
                out.setField(fd, convert(fd, e.getValue()));
            }
        }
        fillOptional(out, type);
        return out.build();
    }

    private static void fillOptional(DynamicMessage.Builder out, Descriptors.Descriptor type) {
        for (Descriptors.FieldDescriptor fd : type.getFields()) {
            if (fd.isRepeated() || !fd.hasPresence() || fd.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) continue;
            if (fd.getRealContainingOneof() != null || out.hasField(fd)) continue;
            out.setField(fd, fd.getDefaultValue());
        }
    }

    private final class Ctx implements Eval.Scope {
        private final Provider.Entry game;
        private final String sourceKey;
        private final Provider.Server server;
        private final JsonElement current;
        private final String key;
        private final JsonElement parent;

        Ctx(Provider.Entry game, String sourceKey, Provider.Server server, JsonElement current, String key, JsonElement parent) {
            this.game = game;
            this.sourceKey = sourceKey;
            this.server = server;
            this.current = current;
            this.key = key;
            this.parent = parent;
        }

        Ctx at(JsonElement element, String key, JsonElement parent) {
            return new Ctx(game, sourceKey, server, element, key, parent);
        }

        @Override
        public boolean hasSource(String name) {
            return provider.hasSource(name);
        }

        @Override
        public JsonElement source(String name) {
            return provider.source(name).get(sourceKey);
        }

        @Override
        public JsonElement current() {
            return current;
        }

        @Override
        public JsonElement context(String name) {
            return switch (name) {
                case "this" -> current;
                case "parent" -> parent;
                case "key" -> key == null ? null : new JsonPrimitive(key);
                case "servers" -> throw new Config.ConfigException("@servers only works as each: \"@servers\"");
                default -> provider.context(name, game, server);
            };
        }
    }
}
