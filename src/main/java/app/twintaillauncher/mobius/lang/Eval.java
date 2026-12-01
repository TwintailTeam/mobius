package app.twintaillauncher.mobius.lang;

import app.twintaillauncher.mobius.config.Config;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Eval {
    private Eval() { }

    public interface Scope {
        boolean hasSource(String name);

        JsonElement source(String name);

        JsonElement current();

        JsonElement context(String name);
    }

    public record Element(JsonElement value) implements Scope {
        @Override
        public boolean hasSource(String name) {
            return false;
        }

        @Override
        public JsonElement source(String name) {
            return null;
        }

        @Override
        public JsonElement current() {
            return value;
        }

        @Override
        public JsonElement context(String name) {
            return name.equals("this") ? value : null;
        }
    }

    public static List<JsonElement> select(String expression, JsonElement root) {
        return values(Parser.value(expression), new Element(root));
    }

    public static JsonElement first(String expression, JsonElement root) {
        List<JsonElement> all = select(expression, root);
        return all.isEmpty() ? null : all.getFirst();
    }

    public static List<JsonElement> values(Expr.Value value, Scope scope) {
        return switch (value) {
            case Expr.Lit lit -> List.of(lit.value());
            case Expr.Alt alt -> alternatives(alt, scope);
            case Expr.Path path -> path(path, scope);
        };
    }

    public static JsonElement first(Expr.Value value, Scope scope) {
        List<JsonElement> all = values(value, scope);
        return all.isEmpty() ? null : all.getFirst();
    }

    public static String text(Expr.Value value, Scope scope) {
        JsonElement v = first(value, scope);
        return v == null || !v.isJsonPrimitive() ? "" : v.getAsString();
    }

    private static List<JsonElement> alternatives(Expr.Alt alt, Scope scope) {
        for (Expr.Value option : alt.options()) {
            List<JsonElement> found = values(option, scope);
            if (option instanceof Expr.Lit) return found;
            boolean blank = found.size() == 1 && found.getFirst().isJsonPrimitive() && found.getFirst().getAsString().isEmpty();
            if (!found.isEmpty() && !blank) return found;
        }
        return List.of();
    }

    private static List<JsonElement> path(Expr.Path path, Scope scope) {
        JsonElement root;
        List<Expr.Step> steps = path.steps();
        if (path.context()) {
            root = scope.context(path.head());
        } else if (scope.hasSource(path.head())) {
            root = scope.source(path.head());
        } else if (scope.current() != null) {
            root = scope.current();
            steps = new ArrayList<>(steps);
            steps.addFirst(new Expr.Field(path.head()));
        } else {
            throw new Config.ConfigException("'" + path.head() + "' is not a source, and there is no element here to read it from");
        }
        return walk(root, steps, scope);
    }

    public static List<JsonElement> walk(JsonElement root, List<Expr.Step> steps, Scope scope) {
        List<JsonElement> current = new ArrayList<>();
        if (root != null && !root.isJsonNull()) current.add(root);
        for (Expr.Step step : steps) {
            List<JsonElement> next = new ArrayList<>();
            for (JsonElement element : current) apply(step, element, next, scope);
            current = next;
            if (current.isEmpty()) break;
        }
        return current;
    }

    private static void apply(Expr.Step step, JsonElement in, List<JsonElement> out, Scope scope) {
        switch (step) {
            case Expr.Field field -> {
                if (!in.isJsonObject()) return;
                JsonElement v = in.getAsJsonObject().get(field.name());
                if (v != null && !v.isJsonNull()) out.add(v);
            }
            case Expr.Index index -> {
                if (!in.isJsonArray()) return;
                JsonArray array = in.getAsJsonArray();
                if (index.index() < array.size()) out.add(array.get(index.index()));
            }
            case Expr.All ignored -> {
                if (in.isJsonArray()) {
                    for (JsonElement e : in.getAsJsonArray()) if (!e.isJsonNull()) out.add(e);
                } else if (in.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : in.getAsJsonObject().entrySet()) if (!e.getValue().isJsonNull()) out.add(e.getValue());
                }
            }
            case Expr.Filter filter -> {
                if (!in.isJsonArray()) return;
                List<String> wanted = new ArrayList<>();
                for (Expr.Test test : filter.tests()) wanted.add(render(test.value(), scope));
                for (JsonElement e : in.getAsJsonArray()) {
                    if (e.isJsonObject() && keep(e.getAsJsonObject(), filter.tests(), wanted)) out.add(e);
                }
            }
        }
    }

    private static boolean keep(JsonObject element, List<Expr.Test> tests, List<String> wanted) {
        for (int i = 0; i < tests.size(); i++) {
            Expr.Test test = tests.get(i);
            String want = wanted.get(i);
            JsonElement v = element.get(test.field());
            String have = v != null && v.isJsonPrimitive() ? v.getAsString() : null;
            boolean ok = switch (test.op()) {
                case "=" -> want.equals(have);
                case "!=" -> !want.equals(have);
                case "~=" -> !want.isEmpty() && have != null && have.toLowerCase(Locale.ROOT).contains(want.toLowerCase(Locale.ROOT));
                case "!~=" -> !want.isEmpty() && (have == null || !have.toLowerCase(Locale.ROOT).contains(want.toLowerCase(Locale.ROOT)));
                case "^=" -> !want.isEmpty() && have != null && have.startsWith(want);
                case "!^=" -> !want.isEmpty() && (have == null || !have.startsWith(want));
                default -> false;
            };
            if (!ok) return false;
        }
        return true;
    }

    public static String render(Expr.Template template, Scope scope) {
        StringBuilder out = new StringBuilder();
        for (Object part : template.parts()) {
            if (part instanceof String s) out.append(s);
            else out.append(text((Expr.Value) part, scope));
        }
        return out.toString();
    }

    public static String join(Expr.Template template, Scope scope) {
        StringBuilder out = new StringBuilder();
        for (Object part : template.parts()) {
            if (part instanceof String s) {
                out.append(s);
                continue;
            }
            String piece = text((Expr.Value) part, scope);
            if (piece.isEmpty()) return null;
            out.append(piece);
        }
        return out.toString();
    }

    public static boolean test(Expr.Cond cond, Scope scope) {
        return switch (cond) {
            case Expr.Any any -> any.options().stream().anyMatch(c -> test(c, scope));
            case Expr.Every every -> every.parts().stream().allMatch(c -> test(c, scope));
            case Expr.Not not -> !test(not.inner(), scope);
            case Expr.Exists exists -> values(exists.value(), scope).isEmpty() != exists.present();
            case Expr.Compare compare -> {
                boolean found = false;
                for (JsonElement v : values(compare.value(), scope)) {
                    if (v.isJsonPrimitive() && v.getAsString().equals(compare.literal())) found = true;
                }
                yield found == compare.equal();
            }
            case Expr.Matches matches -> {
                boolean found = false;
                for (JsonElement v : values(matches.value(), scope)) {
                    if (v.isJsonPrimitive() && matches.pattern().matcher(v.getAsString()).matches()) found = true;
                }
                yield found;
            }
        };
    }

    public static boolean test(String condition, Scope scope) {
        return condition == null || condition.isBlank() || test(Parser.condition(condition), scope);
    }

    @SuppressWarnings("unchecked")
    public static JsonElement json(Object value) {
        return switch (value) {
            case null -> com.google.gson.JsonNull.INSTANCE;
            case JsonElement e -> e;
            case Boolean b -> new JsonPrimitive(b);
            case Number n -> new JsonPrimitive(n);
            case List<?> list -> {
                JsonArray array = new JsonArray();
                for (Object o : list) array.add(json(o));
                yield array;
            }
            case Map<?, ?> map -> {
                JsonObject object = new JsonObject();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) object.add(String.valueOf(e.getKey()), json(e.getValue()));
                yield object;
            }
            default -> new JsonPrimitive(String.valueOf(value));
        };
    }
}
