package app.twintaillauncher.mobius.net;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class Loader {
    private Loader() { }

    public record Loaded(Provider provider, Map<String, Map<String, Object>> statics) { }

    public record Loadout(List<Loaded> loaded, List<String> failed, List<String> skipped) { }

    private record Planned(String id, Config.ProviderFile file, String region, Path offline) { }

    public static Loadout load(Map<String, String> flags) {
        Config config = Config.load();
        Path offlineDir = flags.containsKey("offline") ? Path.of(flags.get("offline")) : null;
        String only = flags.get("provider");
        String repoFilter = flags.get("repository");
        String save = flags.get("save-responses");

        List<Planned> planned = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        boolean matched = false;

        for (Config.ProviderFile file : config.providers()) {
            Map<String, Object> yml = file.yml();
            Yml.allow(yml, file.file(), Provider.KEYS);
            if (repoFilter != null && !declaresRepository(yml, repoFilter)) continue;
            boolean providerOn = Yml.bool(yml, "enabled", true);

            for (Map.Entry<String, Object> region : Provider.regions(file).entrySet()) {
                String id = file.name() + "/" + region.getKey();
                if (only != null && !only.equals(id) && !only.equals(file.name())) continue;
                matched = true;
                if (!providerOn || !Yml.bool(Yml.asMap(region.getValue()), "enabled", true)) {
                    System.err.println("provider " + id + " disabled, skipped");
                    skipped.add(id);
                    continue;
                }
                planned.add(new Planned(id, file, region.getKey(), offlineDir == null ? null : offlineDir.resolve(region.getKey())));
            }
        }

        Loaded[] results = new Loaded[planned.size()];
        List<Integer> stragglers = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Loaded>> futures = new ArrayList<>();
            for (Planned p : planned) futures.add(pool.submit(() -> loadOne(config, p, save)));
            for (int i = 0; i < futures.size(); i++) {
                try {
                    results[i] = futures.get(i).get();
                } catch (ExecutionException e) {
                    System.err.println("provider " + planned.get(i).id() + " failed: " + e.getCause().getMessage());
                    stragglers.add(i);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        List<String> failed = new ArrayList<>();
        for (int i : stragglers) {
            try {
                results[i] = loadOne(config, planned.get(i), save);
                System.err.println("provider " + planned.get(i).id() + " recovered on retry");
            } catch (RuntimeException e) {
                System.err.println("provider " + planned.get(i).id() + " failed on retry: " + e.getMessage());
                failed.add(planned.get(i).id());
            }
        }

        if (!matched) {
            throw new Config.ConfigException("no provider matched" + (only == null ? "" : " --provider " + only) + (repoFilter == null ? "" : " --repository " + repoFilter));
        }

        List<Loaded> loaded = new ArrayList<>();
        for (Loaded result : results) if (result != null) loaded.add(result);
        return new Loadout(loaded, failed, skipped);
    }

    public static int report(Loadout all, int code) {
        if (all.failed().isEmpty()) return code;
        System.err.println("failed providers: " + String.join(", ", all.failed()));
        return 1;
    }

    public static void dumpResponses(Loadout all, Map<String, String> flags) {
        String save = flags.get("save-responses");
        if (save == null) return;
        for (Loaded loaded : all.loaded()) loaded.provider().api().dumpTo(Path.of(save).resolve(loaded.provider().regionId()));
    }

    private static Loaded loadOne(Config config, Planned planned, String save) {
        Map<String, Object> yml = planned.file().yml();
        Map<String, Object> region = Yml.asMap(Provider.regions(planned.file()).get(planned.region()));
        Map<String, Object> http = Api.mergeHttp(Api.mergeHttp(config.http(), Yml.map(yml, "http")), Yml.map(region, "http"));
        Map<String, Object> auth = Yml.map(region, "auth").isEmpty() ? Yml.map(yml, "auth") : Yml.map(region, "auth");

        Api api = new Api(http, auth, planned.offline());
        Provider provider = Provider.load(config, planned.file(), planned.region(), api);
        if (save != null) api.dumpTo(Path.of(save).resolve(planned.region()));
        return new Loaded(provider, provider.statics());
    }

    private static boolean declaresRepository(Map<String, Object> yml, String repository) {
        String providerLevel = Provider.repository(yml);
        if (providerLevel.equals(repository)) return true;
        for (Object entry : Yml.map(Yml.map(yml, "catalog"), "entries").values()) {
            if (entry instanceof Map<?, ?> && Yml.string(Yml.asMap(entry), "repository", providerLevel).equals(repository)) return true;
        }
        return false;
    }
}
