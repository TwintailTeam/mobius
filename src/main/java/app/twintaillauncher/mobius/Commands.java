package app.twintaillauncher.mobius;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.manifest.Encoder;
import app.twintaillauncher.mobius.manifest.Json;
import app.twintaillauncher.mobius.manifest.Manifests;
import app.twintaillauncher.mobius.manifest.Repository;
import app.twintaillauncher.mobius.net.Loader;
import app.twintaillauncher.mobius.net.Provider;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class Commands {
    private Commands() { }

    public static int games(Map<String, String> flags) {
        Loader.Loadout all = Loader.load(flags);
        for (Loader.Loaded loaded : all.loaded()) {
            System.out.println("provider: " + loaded.provider().id());
            for (Provider.Entry entry : loaded.provider().entries()) {
                System.out.printf("  %-14s %-12s %-22s servers=%d%n", entry.biz(), entry.status(), entry.primaryId(), entry.servers().size());
                for (Provider.Server server : entry.servers()) {
                    if (entry.servers().size() == 1 && server.code().isEmpty()) continue;
                    System.out.printf("      %-20s %-22s %s%n", server.code(), server.id(), server.description());
                }
            }
        }
        return Loader.report(all, 0);
    }

    public static int extract(List<String> bizFilter, Map<String, String> flags) {
        GsonBuilder builder = new GsonBuilder().serializeNulls();
        if (!flags.containsKey("compact")) builder.setPrettyPrinting();
        Gson gson = builder.create();
        Loader.Loadout all = Loader.load(flags);
        try {
            for (Loader.Loaded loaded : all.loaded()) {
                for (Provider.Entry entry : loaded.provider().entries()) {
                    if (!bizFilter.isEmpty() && !bizFilter.contains(entry.biz())) continue;
                    System.out.println(gson.toJson(Json.of(Manifests.render(loaded.provider(), entry))));
                }
            }
        } finally {
            Loader.dumpResponses(all, flags);
        }
        return Loader.report(all, 0);
    }

    public static int encode(List<String> bizFilter, Map<String, String> flags) throws IOException {
        String repoFilter = flags.get("repository");
        Path outDir = Path.of(flags.getOrDefault("out", "manifests"));
        int level = Integer.parseInt(flags.getOrDefault("level", "19"));
        Files.createDirectories(outDir);

        int written = 0;
        long raw = 0;
        long packed = 0;
        Map<String, List<Map<String, Object>>> index = new LinkedHashMap<>();
        Loader.Loadout all = Loader.load(flags);
        for (Loader.Loaded loaded : all.loaded()) {
            Provider provider = loaded.provider();
            for (Provider.Entry entry : provider.entries()) {
                if (!bizFilter.isEmpty() && !bizFilter.contains(entry.biz())) continue;
                String repository = entry.repository();
                if (repoFilter != null && !repoFilter.equals(repository)) continue;
                Path repoDir = outDir.resolve(repository);
                Files.createDirectories(repoDir);
                Path file = Manifests.file(repoDir, entry);

                DynamicMessage rendered = Manifests.render(provider, entry);
                byte[] serialized = Manifests.appendPrevious(rendered, entry, file, flags).toByteArray();
                byte[] compressed = Encoder.compress(serialized, level);
                Files.write(file, compressed);

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", entry.biz());
                row.put("name", Manifests.displayName(rendered, entry, loaded.statics().get(entry.key())));
                row.put("game_key", entry.key());
                row.put("region", provider.regionId());
                row.put("region_name", provider.regionName());
                row.put("publisher", provider.name());
                row.put("manifest", file.getFileName().toString());
                row.put("size", compressed.length);
                List<Map<String, String>> servers = new ArrayList<>();
                for (Provider.Server s : entry.servers()) {
                    if (s.code().isEmpty()) continue;
                    Map<String, String> server = new LinkedHashMap<>();
                    server.put("display_name", s.description().isEmpty() ? s.name() : s.description());
                    server.put("id", s.code());
                    servers.add(server);
                }
                if (!servers.isEmpty()) row.put("servers", servers);
                index.computeIfAbsent(repository, k -> new ArrayList<>()).add(row);

                raw += serialized.length;
                packed += compressed.length;
                written++;
                System.out.printf("%-19s %9d -> %8d bytes  %s%n", entry.biz(), serialized.length, compressed.length, file);
            }
        }
        if (written == 0) {
            System.err.println("nothing matched" + (bizFilter.isEmpty() ? "" : ": " + bizFilter));
            return 1;
        }
        System.out.printf("%d manifests, %d -> %d bytes (%.1f%% of protobuf)%n", written, raw, packed, 100.0 * packed / raw);
        boolean merge = !bizFilter.isEmpty() || !all.failed().isEmpty() || !all.skipped().isEmpty() || flags.containsKey("provider");
        for (Map.Entry<String, List<Map<String, Object>>> repo : index.entrySet()) {
            Repository.write(Config.load(), repo.getKey(), outDir.resolve(repo.getKey()), repo.getValue(), merge);
        }
        return Loader.report(all, 0);
    }

    public static int decode(List<String> bizFilter, Map<String, String> flags) throws IOException {
        Path outDir = Path.of(flags.getOrDefault("out", "manifests"));
        String repoFilter = flags.get("repository");
        String jsonOut = flags.get("json-out");
        Descriptors.Descriptor descriptor = Encoder.descriptorFor(flags.getOrDefault("message", "TwintailManifest"));
        if (!Files.isDirectory(outDir)) throw new Config.ConfigException(outDir + " is not a directory");

        List<Path> files = new ArrayList<>();
        try (Stream<Path> repos = Files.list(outDir)) {
            for (Path repo : repos.sorted().toList()) {
                if (!Files.isDirectory(repo)) continue;
                if (repoFilter != null && !repo.getFileName().toString().equals(repoFilter)) continue;
                try (Stream<Path> manifests = Files.list(repo)) {
                    for (Path file : manifests.sorted().toList()) {
                        String name = file.getFileName().toString();
                        if (!name.endsWith(".ttm")) continue;
                        if (!bizFilter.isEmpty() && !bizFilter.contains(name.substring(0, name.length() - 4))) continue;
                        files.add(file);
                    }
                }
            }
        }
        if (files.isEmpty()) {
            System.err.println("no .ttm files matched");
            return 1;
        }

        Gson pretty = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
        for (Path file : files) {
            String text = pretty.toJson(Json.of(Encoder.decode(descriptor, Files.readAllBytes(file))));
            if (jsonOut == null) {
                System.out.println("=== " + file);
                System.out.println(text);
            } else {
                Path target = Path.of(jsonOut).resolve(outDir.relativize(file).toString().replaceAll("\\.ttm$", ".json"));
                Files.createDirectories(target.getParent());
                Files.writeString(target, text + System.lineSeparator());
                System.out.printf("%-42s -> %s%n", file, target);
            }
        }
        return 0;
    }
}
