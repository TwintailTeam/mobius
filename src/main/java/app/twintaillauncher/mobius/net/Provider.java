package app.twintaillauncher.mobius.net;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.lang.Expr;
import app.twintaillauncher.mobius.lang.Parser;
import app.twintaillauncher.mobius.lang.Vars;
import app.twintaillauncher.mobius.manifest.Schema;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

public final class Provider {
    public static final List<String> KEYS = List.of("enabled", "repository", "vars", "http", "auth", "regions", "catalog", "sources");
    public static final List<String> REGION_KEYS = List.of("name", "enabled", "vars", "http", "auth");
    private static final List<String> SOURCE_KEYS = List.of("enabled", "url", "method", "body", "headers", "content_type", "auth", "expect", "root", "key", "when", "params", "required", "entries", "concurrency", "probe");
    private static final List<String> PROBE_KEYS = List.of("vary", "from", "walk", "attempts", "wrap", "lines", "patch", "stop_after", "concurrency", "filter");
    private static final List<String> STATIC_CATALOG_KEYS = List.of("mode", "biz", "entries");
    private static final List<String> DYNAMIC_CATALOG_KEYS = List.of("mode", "from", "biz", "status", "servers", "entries");
    private static final List<String> STATIC_ENTRY_KEYS = List.of("enabled", "biz", "status", "repository", "vars", "regions");
    private static final List<String> DYNAMIC_ENTRY_KEYS = List.of("enabled", "vars");
    private static final List<String> ENTRY_REGION_KEYS = List.of("enabled", "vars");
    private static final List<String> STATUS_KEYS = List.of("from", "map", "else");
    private static final Set<String> SERVER_BUILTINS = Set.of("each", "id", "code", "name", "description");

    private final String name;
    private final String regionId;
    private final String regionName;
    private final Map<String, Object> yml;
    private final Map<String, String> vars = new LinkedHashMap<>();
    private final Map<String, Map<String, JsonElement>> sources = new LinkedHashMap<>();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Map<String, Object>> statics = new LinkedHashMap<>();
    private final Map<String, JsonElement> staticJson = new LinkedHashMap<>();
    private final Config config;
    private Map<String, Object> schema;
    private Api api;

    private Provider(Config config, String name, String regionId, String regionName, Map<String, Object> yml) {
        this.config = config;
        this.name = name;
        this.regionId = regionId;
        this.regionName = regionName;
        this.yml = yml;
    }

    public static Map<String, Object> regions(Config.ProviderFile file) {
        Map<String, Object> regions = Yml.map(file.yml(), "regions");
        if (regions.isEmpty()) {
            Map<String, Object> global = new LinkedHashMap<>();
            global.put("global", Map.of("name", "Global"));
            return global;
        }
        for (Map.Entry<String, Object> e : regions.entrySet()) {
            Map<String, Object> region = e.getValue() == null ? new LinkedHashMap<>() : Yml.asMap(e.getValue());
            Yml.allow(region, file.file() + " regions." + e.getKey(), REGION_KEYS);
        }
        return regions;
    }

    public static String repository(Map<String, Object> yml) {
        return Yml.string(yml, "repository", "games");
    }

    public static Provider load(Config config, Config.ProviderFile file, String regionId, Api api) {
        Map<String, Object> yml = file.yml();
        Yml.allow(yml, file.file(), KEYS);
        Map<String, Object> region = Yml.asMap(regions(file).get(regionId));
        Provider provider = new Provider(config, file.name(), regionId, Yml.string(region, "name", regionId), yml);
        provider.api = api;

        for (Map.Entry<String, Object> e : Yml.map(yml, "vars").entrySet()) provider.vars.put(e.getKey(), String.valueOf(e.getValue()));
        for (Map.Entry<String, Object> e : Yml.map(region, "vars").entrySet()) provider.vars.put(e.getKey(), String.valueOf(e.getValue()));
        provider.vars.put("region", regionId);
        provider.vars.put("region_name", provider.regionName);
        provider.vars.putAll(Vars.resolve(provider.vars));

        provider.schema = Schema.load(config, "schemas/" + file.name() + ".yml", config.repository(repository(yml)));
        provider.index(false);
        provider.discover();
        provider.loadStatics();
        provider.index(true);
        return provider;
    }

    private void index(boolean perServer) {
        for (Map.Entry<String, Object> entry : Yml.map(yml, "sources").entrySet()) {
            String sourceName = entry.getKey();
            Map<String, Object> source = Yml.asMap(entry.getValue());
            Yml.allow(source, "source " + sourceName, SOURCE_KEYS);
            if (!Yml.bool(source, "enabled", true)) continue;
            boolean shared = source.containsKey("key");
            if (shared == perServer) continue;
            if (!source.containsKey("url")) throw new Config.ConfigException(Yml.where(source) + ": source " + sourceName + " needs a url");
            sources.put(sourceName, shared ? indexShared(sourceName, source) : indexPerServer(sourceName, source));
        }
    }

    private Map<String, JsonElement> indexShared(String sourceName, Map<String, Object> source) {
        Api.check(sourceName, source, vars);
        JsonObject body = api.fetch(sourceName, sourceName, source, vars, Map.of());
        String key = Yml.string(source, "key", "");
        Map<String, JsonElement> byId = new LinkedHashMap<>();
        for (JsonElement element : root(source, body)) {
            JsonElement k = Eval.first(key, element);
            if (k == null || !k.isJsonPrimitive()) continue;
            byId.putIfAbsent(k.getAsString(), element);
        }
        return byId;
    }

    private static List<JsonElement> root(Map<String, Object> source, JsonElement body) {
        String root = Yml.string(source, "root", "").trim();
        if (root.isEmpty()) return List.of(body);
        return Eval.select(root, body);
    }

    private Map<String, JsonElement> indexPerServer(String sourceName, Map<String, Object> source) {
        if (!Yml.map(source, "probe").isEmpty()) return indexProbe(sourceName, source);
        boolean optional = !Yml.bool(source, "required", false);
        List<String> only = Yml.stringList(source, "entries");

        List<Entry> owners = new ArrayList<>();
        List<Server> targets = new ArrayList<>();
        List<Map<String, String>> binds = new ArrayList<>();
        for (Entry game : entries) {
            if (!only.isEmpty() && !only.contains(game.key())) continue;
            for (Server server : game.servers()) {
                Map<String, String> bound = bind(source, game, server);
                if (bound == null) continue;
                Api.check(sourceName, source, bound);
                owners.add(game);
                targets.add(server);
                binds.add(bound);
            }
        }

        Map<String, JsonElement> byId = new LinkedHashMap<>();
        Semaphore limit = new Semaphore(Math.max(1, Yml.integer(source, "concurrency", 8)));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonObject>> futures = new ArrayList<>();
            for (int i = 0; i < targets.size(); i++) {
                Server server = targets.get(i);
                Map<String, String> bound = binds.get(i);
                futures.add(pool.submit(() -> {
                    limit.acquire();
                    try {
                        return api.fetch(sourceName + "_" + server.id(), sourceName, source, bound, Map.of());
                    } finally {
                        limit.release();
                    }
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    List<JsonElement> found = root(source, futures.get(i).get());
                    if (!found.isEmpty()) byId.put(targets.get(i).id(), found.getFirst());
                } catch (ExecutionException e) {
                    if (!optional) throw e.getCause() instanceof Api.ApiException apiError ? apiError : new Api.ApiException(sourceName + ": " + e.getCause().getMessage());
                    System.err.println("warn: " + sourceName + " unavailable for " + owners.get(i).biz() + "/" + targets.get(i).id() + ": " + e.getCause().getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return byId;
    }

    private Map<String, String> bind(Map<String, Object> source, Entry game, Server server) {
        Scope scope = new Scope(game, server);
        Object when = source.get("when");
        if (when != null && !Eval.test(Vars.expand(String.valueOf(when), game.vars()), scope)) return null;
        Map<String, String> bound = new LinkedHashMap<>(game.vars());
        for (Map.Entry<String, Object> p : Yml.map(source, "params").entrySet()) {
            String value = Eval.text(Parser.value(Vars.expand(String.valueOf(p.getValue()), game.vars())), scope);
            if (value.isEmpty()) return null;
            bound.put(p.getKey(), value);
        }
        return bound;
    }

    private Map<String, JsonElement> indexProbe(String sourceName, Map<String, Object> source) {
        Map<String, Object> probe = Yml.map(source, "probe");
        Yml.allow(probe, "source " + sourceName + " probe", PROBE_KEYS);
        String param = Yml.required(probe, "vary", "probe");
        String from = Yml.required(probe, "from", "probe");
        int attempts = Yml.integer(probe, "attempts", 12);
        int wrap = Yml.integer(probe, "wrap", 9);
        String walk = Yml.string(probe, "walk", "down");
        int lines = Yml.integer(probe, "lines", 1);
        int stopAfter = Yml.integer(probe, "stop_after", 0);
        int patch = Yml.integer(probe, "patch", -1);
        int concurrency = Math.max(1, Yml.integer(probe, "concurrency", 8));
        String keep = Yml.string(probe, "filter", "");
        List<String> only = Yml.stringList(source, "entries");

        Map<String, JsonElement> byId = new LinkedHashMap<>();
        for (Entry game : entries) {
            if (!only.isEmpty() && !only.contains(game.key())) continue;
            for (Server server : game.servers()) {
                String start = Eval.text(Parser.value(Vars.expand(from, game.vars())), new Scope(game, server));
                if (start.isEmpty()) continue;
                Map<String, String> fixed = bind(source, game, server);
                if (fixed == null) continue;
                Map<String, String> sample = new LinkedHashMap<>(fixed);
                sample.put(param, start);
                Api.check(sourceName, source, sample);

                JsonArray kept = new JsonArray();
                for (List<String> line : candidates(walk, start, attempts, wrap, lines, patch)) {
                    for (JsonObject body : fetchParallel(sourceName, source, server, fixed, param, line, concurrency)) {
                        if (!Eval.test(keep, new Eval.Element(body))) continue;
                        kept.add(body);
                        if (stopAfter > 0 && kept.size() >= stopAfter) break;
                    }
                    if (stopAfter > 0 && kept.size() >= stopAfter) break;
                }
                if (!kept.isEmpty()) byId.put(server.id(), kept);
            }
        }
        return byId;
    }

    private List<JsonObject> fetchParallel(String sourceName, Map<String, Object> source, Server server, Map<String, String> fixed, String param, List<String> line, int concurrency) {
        List<JsonObject> answers = new ArrayList<>();
        Semaphore limit = new Semaphore(concurrency);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonObject>> futures = new ArrayList<>();
            for (String candidate : line) {
                Map<String, String> bound = new LinkedHashMap<>(fixed);
                bound.put(param, candidate);
                futures.add(pool.submit(() -> {
                    limit.acquire();
                    try {
                        return api.fetch(sourceName + "_" + server.id() + "_" + candidate, sourceName, source, bound, Map.of());
                    } finally {
                        limit.release();
                    }
                }));
            }
            for (Future<JsonObject> future : futures) {
                try {
                    answers.add(future.get());
                } catch (ExecutionException e) {
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return answers;
    }

    public static List<List<String>> candidates(String walk, String version, int attempts, int wrap, int lines, int patch) {
        int[] n = parseVersion(version);
        if (n == null || n.length < 2) return List.of();

        List<List<String>> groups = new ArrayList<>();
        List<String> out = new ArrayList<>();
        if (walk.equals("minor_lines")) {
            int minor = n.length - 2;
            for (int line = 0; line < lines && out.size() < attempts; line++) {
                List<String> group = new ArrayList<>();
                n[minor]--;
                if (n[minor] < 0) {
                    if (minor == 0) break;
                    n[minor] = wrap;
                    n[minor - 1]--;
                    if (n[minor - 1] < 0) break;
                }
                for (int last = patch < 0 ? wrap : patch; last >= 0 && out.size() < attempts; last--) {
                    n[n.length - 1] = last;
                    group.add(join(n));
                    out.add(join(n));
                }
                if (!group.isEmpty()) groups.add(group);
            }
            return groups;
        }

        for (int step = 0; step < attempts; step++) {
            int i = n.length - 1;
            while (i >= 0 && n[i] == 0) {
                n[i] = wrap;
                i--;
            }
            if (i < 0) break;
            n[i]--;
            out.add(join(n));
        }
        return out.isEmpty() ? List.of() : List.of(out);
    }

    private static int[] parseVersion(String version) {
        String[] parts = version.split("\\.");
        int[] n = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                n[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return n;
    }

    private static String join(int[] n) {
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < n.length; j++) {
            if (j > 0) sb.append('.');
            sb.append(n[j]);
        }
        return sb.toString();
    }

    private void discover() {
        Map<String, Object> catalog = Yml.map(yml, "catalog");
        String mode = Yml.required(catalog, "mode", "catalog");
        switch (mode) {
            case "static" -> discoverStatic(catalog);
            case "dynamic" -> discoverDynamic(catalog);
            default -> throw new Config.ConfigException(Yml.where(catalog, "mode") + ": catalog mode must be static or dynamic, got '" + mode + "'");
        }
    }

    private void discoverStatic(Map<String, Object> catalog) {
        Yml.allow(catalog, "catalog (static)", STATIC_CATALOG_KEYS);
        for (Map.Entry<String, Object> entry : Yml.map(catalog, "entries").entrySet()) {
            String key = entry.getKey();
            Map<String, Object> game = entry.getValue() == null ? new LinkedHashMap<>() : Yml.asMap(entry.getValue());
            Yml.allow(game, "catalog entry " + key, STATIC_ENTRY_KEYS);
            if (!Yml.bool(game, "enabled", true)) continue;
            Map<String, Object> here = Map.of();
            Map<String, Object> gameRegions = Yml.map(game, "regions");
            if (!gameRegions.isEmpty()) {
                if (!gameRegions.containsKey(regionId)) continue;
                here = gameRegions.get(regionId) == null ? Map.of() : Yml.asMap(gameRegions.get(regionId));
                Yml.allow(here, "catalog entry " + key + " region " + regionId, ENTRY_REGION_KEYS);
                if (!Yml.bool(here, "enabled", true)) continue;
            }
            Map<String, String> entryVars = entryVars(key, game, here);
            String biz = Vars.expand(Yml.string(game, "biz", Yml.string(catalog, "biz", "${entry}_${region}")), entryVars);
            entryVars.put("biz", biz);
            String repository = Yml.string(game, "repository", repository(yml));
            entries.add(new Entry(key, biz, key, Yml.string(game, "status", "available"), repository, List.of(new Server(key, "", "", "", Map.of())), entryVars));
        }
        if (entries.isEmpty()) System.err.println("warn: provider " + id() + " publishes nothing in region " + regionId);
    }

    private Map<String, String> entryVars(String key, Map<String, Object> game, Map<String, Object> here) {
        Map<String, String> out = new LinkedHashMap<>(vars);
        out.put("entry", key);
        for (Map.Entry<String, Object> v : Yml.map(game, "vars").entrySet()) out.put(v.getKey(), String.valueOf(v.getValue()));
        for (Map.Entry<String, Object> v : Yml.map(here, "vars").entrySet()) out.put(v.getKey(), String.valueOf(v.getValue()));
        return Vars.resolve(out);
    }

    private void discoverDynamic(Map<String, Object> catalog) {
        Yml.allow(catalog, "catalog (dynamic)", DYNAMIC_CATALOG_KEYS);
        String from = Yml.required(catalog, "from", "catalog");
        Expr.Value biz = Parser.value(Yml.string(catalog, "biz", "biz"));
        Map<String, Object> status = Yml.map(catalog, "status");
        Yml.allow(status, "catalog status", STATUS_KEYS);
        Map<String, Object> servers = Yml.map(catalog, "servers");
        Map<String, Object> declared = Yml.map(catalog, "entries");

        for (Map.Entry<String, JsonElement> entry : source(from).entrySet()) {
            String primaryId = entry.getKey();
            Eval.Element element = new Eval.Element(entry.getValue());
            String gameBiz = Eval.text(biz, element);
            if (gameBiz.isEmpty()) gameBiz = primaryId;
            String suffix = "_" + regionId;
            String key = gameBiz.endsWith(suffix) ? gameBiz.substring(0, gameBiz.length() - suffix.length()) : gameBiz;
            Map<String, Object> game = declared.get(key) == null ? new LinkedHashMap<>() : Yml.asMap(declared.get(key));
            Yml.allow(game, "catalog entry " + key, DYNAMIC_ENTRY_KEYS);
            if (!Yml.bool(game, "enabled", true)) continue;

            List<Server> found = new ArrayList<>();
            if (!servers.isEmpty()) {
                for (JsonElement server : Eval.values(Parser.value(Yml.required(servers, "each", "catalog servers")), element)) {
                    Eval.Element at = new Eval.Element(server);
                    String id = Eval.text(Parser.value(Yml.required(servers, "id", "catalog servers")), at).trim();
                    if (id.isEmpty()) continue;
                    Map<String, String> fields = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> f : servers.entrySet()) {
                        if (SERVER_BUILTINS.contains(f.getKey())) continue;
                        String value = Eval.text(Parser.value(String.valueOf(f.getValue())), at).trim();
                        if (!value.isEmpty()) fields.put(f.getKey(), value);
                    }
                    found.add(new Server(id, field(servers, "code", at), field(servers, "name", at), field(servers, "description", at), fields));
                }
            }
            if (found.isEmpty()) found.add(new Server(primaryId, "", "", "", Map.of()));
            Map<String, String> entryVars = entryVars(key, game, Map.of());
            entryVars.put("biz", gameBiz);
            entries.add(new Entry(key, gameBiz, primaryId, status(status, element), repository(yml), found, entryVars));
        }
    }

    private static String field(Map<String, Object> servers, String key, Eval.Element at) {
        Object expression = servers.get(key);
        return expression == null ? "" : Eval.text(Parser.value(String.valueOf(expression)), at).trim();
    }

    private static String status(Map<String, Object> status, Eval.Element element) {
        String fallback = Yml.string(status, "else", "unknown");
        if (status.isEmpty()) return "available";
        String raw = Eval.text(Parser.value(Yml.required(status, "from", "catalog status")), element);
        if (raw.isEmpty()) return fallback;
        Object mapped = Yml.map(status, "map").get(raw);
        return mapped == null ? fallback : String.valueOf(mapped);
    }

    private void loadStatics() {
        for (Entry game : entries) {
            if (statics.containsKey(game.key())) continue;
            String file = "static_configs/" + game.key() + ".yml";
            if (!config.exists(file)) continue;
            Map<String, Object> raw = config.read(file);
            Map<String, Object> base = new LinkedHashMap<>(raw);
            base.remove("regions");
            Yml.inherit(base, raw);
            Map<String, Object> over = Yml.map(raw, "regions");
            Map<String, Object> merged = over.get(regionId) == null ? base : Yml.merge(base, Yml.asMap(over.get(regionId)));
            Schema.checkStatics(merged, schema);
            Map<String, Object> expanded = Yml.asMap(Vars.deep(merged, game.vars()));
            statics.put(game.key(), expanded);
            staticJson.put(game.key(), Eval.json(expanded));
        }
    }

    public JsonObject entryJson(Entry game) {
        JsonObject out = new JsonObject();
        out.addProperty("id", game.primaryId());
        out.addProperty("key", game.key());
        out.addProperty("biz", game.biz());
        out.addProperty("status", game.status());
        return out;
    }

    public JsonObject regionJson() {
        JsonObject out = new JsonObject();
        out.addProperty("id", regionId);
        out.addProperty("name", regionName);
        return out;
    }

    public final class Scope implements Eval.Scope {
        private final Entry game;
        private final Server server;

        public Scope(Entry game, Server server) {
            this.game = game;
            this.server = server;
        }

        @Override
        public boolean hasSource(String name) {
            return sources.containsKey(name);
        }

        @Override
        public JsonElement source(String name) {
            return sources.get(name).get(server.id());
        }

        @Override
        public JsonElement current() {
            return null;
        }

        @Override
        public JsonElement context(String name) {
            return Provider.this.context(name, game, server);
        }
    }

    public JsonElement context(String name, Entry game, Server server) {
        return switch (name) {
            case "static" -> staticJson.get(game.key());
            case "entry" -> entryJson(game);
            case "server" -> server == null ? null : server.json();
            case "region" -> regionJson();
            default -> throw new Config.ConfigException("@" + name + " does not exist here (known: @static @entry @server @region, and @this @parent @key inside each:)");
        };
    }

    public void putSource(String name, String id, JsonElement value) {
        sources.computeIfAbsent(name, k -> new LinkedHashMap<>()).put(id, value);
    }

    public Map<String, JsonElement> source(String name) {
        Map<String, JsonElement> s = sources.get(name);
        if (s == null) throw new Config.ConfigException("unknown source '" + name + "' in provider " + id());
        return s;
    }

    public Map<String, Object> sourceConfig(String name) {
        return Yml.map(Yml.map(yml, "sources"), name);
    }

    public boolean hasSource(String name) {
        return sources.containsKey(name);
    }

    public String name() {
        return name;
    }

    public String regionId() {
        return regionId;
    }

    public String regionName() {
        return regionName;
    }

    public String id() {
        return name + "/" + regionId;
    }

    public List<Entry> entries() {
        return entries;
    }

    public Api api() {
        return api;
    }

    public Map<String, Object> yml() {
        return yml;
    }

    public Map<String, Object> schema() {
        return schema;
    }

    public Map<String, Map<String, Object>> statics() {
        return statics;
    }

    public record Server(String id, String code, String name, String description, Map<String, String> fields) {
        public JsonObject json() {
            JsonObject out = new JsonObject();
            out.addProperty("id", id);
            if (!code.isEmpty()) out.addProperty("code", code);
            if (!name.isEmpty()) out.addProperty("name", name);
            if (!description.isEmpty()) out.addProperty("description", description);
            for (Map.Entry<String, String> f : fields.entrySet()) out.add(f.getKey(), new JsonPrimitive(f.getValue()));
            return out;
        }
    }

    public record Entry(String key, String biz, String primaryId, String status, String repository, List<Server> servers, Map<String, String> vars) { }
}
