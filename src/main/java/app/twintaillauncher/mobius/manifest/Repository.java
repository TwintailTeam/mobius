package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.lang.Parser;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Repository {
    private Repository() { }

    public static void write(Config config, String id, Path outDir, List<Map<String, Object>> entries, boolean merge) throws IOException {
        Map<String, Object> meta = config.repository(id);
        List<Object> manifests = new ArrayList<>();
        for (Map<String, Object> entry : entries) manifests.add(entry.get("manifest"));

        Map<String, Object> entryTemplate = Yml.map(meta, "entry");
        String groupBy = Yml.string(meta, "group_by", null);
        List<Object> rendered = new ArrayList<>();

        if (groupBy == null) {
            for (Map<String, Object> entry : entries) rendered.add(render(entryTemplate, entry));
        } else {
            Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
            for (Map<String, Object> entry : entries) groups.computeIfAbsent(String.valueOf(entry.get(groupBy)), k -> new ArrayList<>()).add(entry);
            Map<String, Object> groupTemplate = Yml.map(meta, "group");
            String nameField = templateField(groupTemplate, "@name");
            for (Map.Entry<String, List<Map<String, Object>>> group : groups.entrySet()) {
                Map<String, Object> global = group.getValue().stream().filter(member -> "global".equals(member.get("region"))).findFirst().orElse(null);
                List<Object> members = new ArrayList<>();
                for (Map<String, Object> entry : group.getValue()) members.add(render(entryTemplate, entry));
                Map<String, Object> vars = new LinkedHashMap<>(global == null ? group.getValue().getFirst() : global);
                vars.put("key", group.getKey());
                vars.put("members", members);
                Object node = render(groupTemplate, vars);
                if (merge && global == null && nameField != null && node instanceof Map<?, ?> map) map.remove(nameField);
                rendered.add(node);
            }
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("manifests", manifests);
        vars.put("entries", rendered);
        JsonElement fresh = new Gson().toJsonTree(render(Yml.map(meta, "output"), vars));

        Path file = outDir.resolve("repository.json");
        if (merge && Files.exists(file)) {
            JsonElement existing = JsonParser.parseString(Files.readString(file));
            if (existing.isJsonObject() && fresh.isJsonObject()) fresh = mergeObject(existing.getAsJsonObject(), fresh.getAsJsonObject());
        }
        if (fresh.isJsonObject()) prune(fresh.getAsJsonObject(), outDir, meta);
        Files.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(fresh) + "\n");
        int wroteEntries = counted(fresh, templateField(Yml.map(meta, "output"), "@entries"), rendered.size());
        int wroteManifests = counted(fresh, templateField(Yml.map(meta, "output"), "@manifests"), manifests.size());
        System.out.println("wrote " + file + "  (" + wroteEntries + " entries, " + wroteManifests + " manifests" + (merge ? ", " + rendered.size() + " from this run)" : ")"));
    }

    @SuppressWarnings("unchecked")
    private static Object render(Object template, Map<String, Object> vars) {
        switch (template) {
            case String text when text.startsWith("@") -> {
                return Eval.first(Parser.value(text), new Values(vars));
            }
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) {
                    Object value = render(e.getValue(), vars);
                    if (value != null) out.put(e.getKey(), value);
                }
                return out;
            }
            case List<?> list -> {
                List<Object> out = new ArrayList<>();
                for (Object item : list) {
                    Object value = render(item, vars);
                    if (value != null) out.add(value);
                }
                return out;
            }
            case null, default -> {
                return template;
            }
        }
    }

    private record Values(Map<String, Object> vars) implements Eval.Scope {
        @Override
        public boolean hasSource(@NotNull String name) {
            return false;
        }

        @Override
        public JsonElement source(@NotNull String name) {
            return null;
        }

        @Override
        public JsonElement current() {
            return null;
        }

        @Override
        public JsonElement context(@NotNull String name) {
            return vars.containsKey(name) ? Eval.json(vars.get(name)) : null;
        }
    }

    private static void prune(JsonObject document, Path outDir, Map<String, Object> meta) {
        for (Map.Entry<String, JsonElement> e : document.entrySet()) {
            if (!e.getValue().isJsonArray()) continue;
            JsonArray kept = new JsonArray();
            for (JsonElement item : e.getValue().getAsJsonArray()) {
                boolean manifest = item.isJsonPrimitive() && item.getAsString().endsWith(".ttm");
                if (manifest && !Files.exists(outDir.resolve(item.getAsString()))) continue;
                kept.add(item);
            }
            e.setValue(kept);
        }

        String entriesField = templateField(Yml.map(meta, "output"), "@entries");
        String idField = templateField(Yml.map(meta, "entry"), "@id");
        if (entriesField == null || idField == null) return;
        JsonElement entries = document.get(entriesField);
        if (entries == null || !entries.isJsonArray()) return;
        String membersField = templateField(Yml.map(meta, "group"), "@members");

        JsonArray keptEntries = new JsonArray();
        for (JsonElement item : entries.getAsJsonArray()) {
            if (!item.isJsonObject()) {
                keptEntries.add(item);
                continue;
            }
            JsonObject entry = item.getAsJsonObject();
            if (membersField == null) {
                if (!missing(entry, idField, outDir)) keptEntries.add(entry);
                continue;
            }
            JsonElement members = entry.get(membersField);
            if (members == null || !members.isJsonArray()) {
                keptEntries.add(entry);
                continue;
            }
            JsonArray keptMembers = new JsonArray();
            for (JsonElement member : members.getAsJsonArray()) {
                if (member.isJsonObject() && missing(member.getAsJsonObject(), idField, outDir)) continue;
                keptMembers.add(member);
            }
            if (keptMembers.isEmpty()) continue;
            entry.add(membersField, keptMembers);
            keptEntries.add(entry);
        }
        document.add(entriesField, keptEntries);
    }

    private static int counted(JsonElement document, String field, int fallback) {
        if (field == null || !document.isJsonObject()) return fallback;
        JsonElement value = document.getAsJsonObject().get(field);
        return value != null && value.isJsonArray() ? value.getAsJsonArray().size() : fallback;
    }

    private static boolean missing(JsonObject object, String idField, Path outDir) {
        JsonElement id = object.get(idField);
        if (id == null || !id.isJsonPrimitive()) return false;
        return !Files.exists(outDir.resolve(id.getAsString() + ".ttm"));
    }

    private static String templateField(Map<String, Object> template, String token) {
        for (Map.Entry<String, Object> field : template.entrySet()) {
            if (token.equals(field.getValue())) return field.getKey();
        }
        return null;
    }

    private static JsonObject mergeObject(JsonObject existing, JsonObject fresh) {
        JsonObject out = existing.deepCopy();
        for (Map.Entry<String, JsonElement> e : fresh.entrySet()) {
            JsonElement was = out.get(e.getKey());
            if (was != null && was.isJsonArray() && e.getValue().isJsonArray()) {
                out.add(e.getKey(), mergeArray(was.getAsJsonArray(), e.getValue().getAsJsonArray()));
            } else if (was != null && was.isJsonObject() && e.getValue().isJsonObject()) {
                out.add(e.getKey(), mergeObject(was.getAsJsonObject(), e.getValue().getAsJsonObject()));
            } else {
                out.add(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static JsonArray mergeArray(JsonArray existing, JsonArray fresh) {
        JsonArray out = new JsonArray();
        List<String> keys = new ArrayList<>();
        for (JsonElement e : existing) {
            out.add(e);
            keys.add(identity(e));
        }
        for (JsonElement e : fresh) {
            int at = keys.indexOf(identity(e));
            if (at < 0) {
                out.add(e);
                keys.add(identity(e));
            } else if (e.isJsonObject() && out.get(at).isJsonObject()) {
                out.set(at, mergeObject(out.get(at).getAsJsonObject(), e.getAsJsonObject()));
            } else {
                out.set(at, e);
            }
        }
        return out;
    }

    private static String identity(JsonElement element) {
        if (!element.isJsonObject()) return element.toString();
        JsonObject object = element.getAsJsonObject();
        for (String key : List.of("id", "key", "display_name", "name")) {
            JsonElement value = object.get(key);
            if (value != null && value.isJsonPrimitive()) return key + "=" + value.getAsString();
        }
        return object.toString();
    }
}
