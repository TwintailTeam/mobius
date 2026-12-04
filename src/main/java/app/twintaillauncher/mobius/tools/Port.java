package app.twintaillauncher.mobius.tools;

import app.twintaillauncher.mobius.manifest.Manifests;
import app.twintaillauncher.mobius.net.Loader.Loaded;
import app.twintaillauncher.mobius.net.Loader;
import app.twintaillauncher.mobius.net.Loader.Loadout;
import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.lang.Parser;
import app.twintaillauncher.mobius.net.Api;
import com.google.gson.Gson;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.manifest.Encoder;
import app.twintaillauncher.mobius.manifest.Generator;
import app.twintaillauncher.mobius.manifest.Json;
import app.twintaillauncher.mobius.net.Provider;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.protobuf.Descriptors;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Port {
    private static final String LANGUAGE = "matching_field matches '[a-z]{2}-[a-z]{2}'";
    private static final String LANGUAGE_OR_MINI = "matching_field matches '(mini-)?[a-z]{2}-[a-z]{2}'";
    private static final List<String> ALL_ROWS = List.of("game_package.full[*]", "game_package.diff[*]", "game_package.variants[*].game_package.full[*]", "game_package.variants[*].game_package.diff[*]", "audio_package[*].package.full[*]", "audio_package[*].package.diff[*]");
    private static final List<String> DIFF_ROWS = List.of("game_package.diff[*]", "game_package.variants[*].game_package.diff[*]", "audio_package[*].package.diff[*]");

    private Port() { }

    public static int run(List<String> bizFilter, Map<String, String> flags) throws IOException {
        String repoFilter = flags.get("repository");
        Path from = Path.of(flags.getOrDefault("from", "."));
        Path outDir = Path.of(flags.getOrDefault("out", "manifests"));
        int level = Integer.parseInt(flags.getOrDefault("level", "19"));
        int pages = Integer.parseInt(flags.getOrDefault("pages", "3"));

        Loadout all = Loader.load(flags);
        List<String> failed = new ArrayList<>(all.failed());
        Gson gson = new Gson();
        int written = 0;

        for (Loaded loaded : all.loaded()) {
            Provider provider = loaded.provider();

            for (Provider.Entry game : provider.entries()) {
                if (!bizFilter.isEmpty() && !bizFilter.contains(game.biz())) continue;
                if (repoFilter != null && !repoFilter.equals(game.repository())) continue;
                Path repoDir = outDir.resolve(game.repository());
                Files.createDirectories(repoDir);
                Descriptors.Descriptor descriptor;
                try {
                    descriptor = Manifests.descriptor(game.repository());
                } catch (Config.ConfigException e) {
                    System.err.println("provider " + provider.id() + " skipped: " + e.getMessage());
                    failed.add(provider.id());
                    continue;
                }

                if ("yostar".equals(flags.get("walk"))) {
                    if (!yostarVersions(provider, game, descriptor, repoDir, level, flags)) {
                        failed.add(game.biz());
                    } else {
                        written++;
                    }
                    continue;
                }

                if ("json".equals(flags.get("walk"))) {
                    if (!jsonHistory(provider, game, descriptor, repoDir, from, level, flags)) {
                        failed.add(game.biz());
                    } else {
                        written++;
                    }
                    continue;
                }

                if ("sophon".equals(flags.get("walk"))) {
                    if (!sophonWalk(provider, game, descriptor, repoDir, from, level, flags)) {
                        failed.add(game.biz());
                    } else {
                        written++;
                    }
                    continue;
                }

                Path json = from.resolve(game.biz() + ".json");
                if (!Files.isRegularFile(json)) {
                    System.err.println("no old manifest for " + game.biz() + " at " + json);
                    continue;
                }

                JsonObject old;
                try {
                    old = gson.fromJson(Files.readString(json), JsonObject.class);
                } catch (RuntimeException e) {
                    System.err.println(json + ": not a json manifest, skipped");
                    failed.add(game.biz());
                    continue;
                }
                if (old == null || !old.has("versions") || !old.get("versions").isJsonArray()) {
                    System.err.println(json + ": no 'versions' array, so nothing to port for " + game.biz() + (old != null && old.has("game_versions") ? " (that file is a game manifest, not a runner one)" : ""));
                    failed.add(game.biz());
                    continue;
                }

                List<String> wanted = new ArrayList<>();
                for (JsonElement v : Json.select(old, "versions[*].version")) wanted.add(v.getAsString());
                if (wanted.isEmpty()) {
                    System.err.println(json + ": 'versions' carries no version strings, skipped");
                    failed.add(game.biz());
                    continue;
                }

                JsonArray history = releases(provider, game, pages, wanted);
                reportGaps(history, game.vars(), game.biz());
                provider.putSource("release", game.servers().getFirst().id(), history);

                Path file = Manifests.file(repoDir, game);
                com.google.protobuf.DynamicMessage message = Manifests.appendPrevious(Manifests.render(provider, game), game, file, flags);
                message = ordered(descriptor, message);
                byte[] compressed = Encoder.compress(message.toByteArray(), level);
                Files.write(file, compressed);
                written++;
                System.out.printf("%-18s %2d/%-2d versions ported -> %s (%d bytes)%n", game.biz(), history.size(), wanted.size(), file, compressed.length);
            }
        }
        Loader.dumpResponses(all, flags);
        if (written == 0) System.err.println("nothing ported");
        return Loader.report(new Loadout(all.loaded(), failed, all.skipped()), written == 0 ? 1 : 0);
    }

    static boolean sophonWalk(Provider provider, Provider.Entry game, Descriptors.Descriptor descriptor, Path repoDir, Path from, int level, Map<String, String> flags) throws IOException {
        Map<String, Object> endpoint = provider.sourceConfig("build_main");
        if (endpoint.isEmpty()) {
            System.err.println(game.biz() + ": provider " + provider.id() + " has no build_main source, skipped");
            return false;
        }
        Map<String, JsonElement> branches = provider.source("branch");

        Map<String, Map<String, JsonObject>> byTag = new LinkedHashMap<>();
        String currentTag = "";
        for (Provider.Server region : game.servers()) {
            JsonObject m = Json.object(branches.get(region.id()), "main");
            if (m == null) continue;
            String tag = Json.text(m, "tag");
            if (tag.isEmpty()) continue;
            if (currentTag.isEmpty()) currentTag = tag;

            List<String> tags = new ArrayList<>();
            tags.add(tag);
            for (List<String> line : Provider.candidates("minor_lines", tag, 40, 9, 30, 0)) tags.addAll(line);

            Map<String, String> fixed = new LinkedHashMap<>();
            fixed.put("branch", Json.text(m, "branch"));
            fixed.put("package_id", Json.text(m, "package_id"));
            fixed.put("password", Json.text(m, "password"));
            fixed.put("plat_app", region.id());

            for (String candidate : tags) {
                Map<String, String> params = new LinkedHashMap<>(fixed);
                params.put("tag", candidate);
                JsonObject body;
                try {
                    body = provider.api().fetch("walk_" + region.id() + "_" + candidate, "sophon_build", endpoint, game.vars(), params);
                } catch (RuntimeException e) {
                    continue;
                }
                JsonObject data = Json.object(body, "data");
                if (data == null || !Eval.test("retcode == 0", new Eval.Element(body))) continue;
                byTag.computeIfAbsent(candidate, k -> new LinkedHashMap<>()).put(region.code(), data);
            }
        }
        if (byTag.isEmpty()) {
            System.err.println(game.biz() + ": sophon answered for no tag, nothing walked");
            return false;
        }

        Map<String, JsonObject> oldByVersion = Dumps.sophonEraHistory(from.resolve(game.biz() + ".json"), game.biz());
        String assumeScenario = flags.getOrDefault("assume-scenario", "");
        String scenarioFrom = flags.getOrDefault("scenario-from", "");

        com.google.protobuf.DynamicMessage message = Manifests.render(provider, game);

        Descriptors.FieldDescriptor manifestField = descriptor.findFieldByName("game_manifest");
        if (manifestField == null || !message.hasField(manifestField)) {
            System.err.println(game.biz() + ": rendered manifest has no game_manifest, nothing walked");
            return false;
        }
        com.google.protobuf.DynamicMessage current = (com.google.protobuf.DynamicMessage) message.getField(manifestField);
        Descriptors.FieldDescriptor listField = current.getDescriptorForType().findFieldByName("version_list");
        com.google.protobuf.DynamicMessage.Builder manifestBuilder = current.toBuilder();
        int walked = 0;
        int backfilled = 0;
        boolean single = game.servers().size() == 1;
        for (Map.Entry<String, Map<String, JsonObject>> entry : byTag.entrySet()) {
            if (entry.getKey().equals(currentTag)) continue;
            JsonObject old = oldByVersion.get(entry.getKey());
            JsonObject version = sophonVersion(entry.getKey(), entry.getValue(), old, single);
            if (!assumeScenario.isEmpty() && Parser.version(entry.getKey()).atLeast(Parser.version(scenarioFrom))) {
                stampScenario(version, assumeScenario);
            }
            String password = Dumps.oldArchivePassword(old);
            if (!password.isEmpty()) stampPassword(version, password);
            JsonObject assets = Dumps.oldAssets(old);
            if (assets != null) version.add("asset_info", assets);
            manifestBuilder.addRepeatedField(listField, Json.message(listField.getMessageType(), version));
            if (diffCount(version) > 0) backfilled++;
            walked++;
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build();
        Path file = Manifests.file(repoDir, game);
        message = Manifests.appendPrevious(message, game, file, flags);
        message = ordered(descriptor, message);
        byte[] compressed = Encoder.compress(message.toByteArray(), level);
        Files.write(file, compressed);
        System.out.printf("%-18s %2d walked + 1 current, %d with diffs ported -> %s (%d bytes)%n", game.biz(), walked, backfilled, file, compressed.length);
        return true;
    }

    static JsonObject sophonVersion(String tag, Map<String, JsonObject> perRegion, JsonObject old, boolean single) {
        JsonObject version = new JsonObject();
        version.addProperty("version", tag);
        if (single) {
            JsonObject pkg = new JsonObject();
            JsonArray full = new JsonArray();
            for (JsonObject data : perRegion.values()) full.addAll(sophonRows(data, false));
            if (!full.isEmpty()) pkg.add("full", full);
            if (Dumps.sophonEra(old)) {
                JsonArray diff = Dumps.oldDiffs(Json.object(old, "game"));
                if (!diff.isEmpty()) pkg.add("diff", diff);
            }
            if (!pkg.isEmpty()) version.add("game_package", pkg);
            JsonArray audio = sophonAudio(perRegion.values().iterator().hasNext() ? perRegion.values().iterator().next() : null, old);
            if (!audio.isEmpty()) version.add("audio_package", audio);
            return version;
        }
        JsonArray variants = new JsonArray();
        for (Map.Entry<String, JsonObject> region : perRegion.entrySet()) {
            JsonArray full = sophonRows(region.getValue(), false);
            if (full.isEmpty()) continue;
            JsonObject pkg = new JsonObject();
            pkg.add("full", full);
            JsonObject variant = new JsonObject();
            variant.addProperty("key", region.getKey());
            variant.add("game_package", pkg);
            variants.add(variant);
        }
        if (!variants.isEmpty()) {
            JsonObject pkg = new JsonObject();
            pkg.add("variants", variants);
            version.add("game_package", pkg);
        }
        return version;
    }

    static JsonArray sophonRows(JsonObject data, boolean audio) {
        JsonArray out = new JsonArray();
        for (JsonElement e : Json.select(data, "manifests[*]")) {
            if (!e.isJsonObject()) continue;
            JsonObject m = e.getAsJsonObject();
            Eval.Element scope = new Eval.Element(m);
            if (audio ? !Eval.test(LANGUAGE, scope) : Eval.test(LANGUAGE_OR_MINI, scope)) continue;
            JsonObject md = Json.object(m, "manifest");
            JsonObject down = Json.object(m, "manifest_download");
            if (md == null || down == null) continue;
            JsonObject sizes = Json.object(m, "deduplicated_stats");
            if (sizes == null) sizes = Json.object(m, "stats");
            JsonObject row = new JsonObject();
            row.addProperty("file_url", Json.text(down, "url_prefix") + "/" + Json.text(md, "id"));
            row.addProperty("file_hash", "md5:" + Json.text(md, "checksum"));
            row.addProperty("compressed_size", sizes == null ? "0" : Json.text(sizes, "compressed_size"));
            row.addProperty("decompressed_size", sizes == null ? "0" : Json.text(sizes, "uncompressed_size"));
            if (Json.object(m, "chunk_download") != null) row.addProperty("resource_base_url", Json.text(m, "chunk_download.url_prefix"));
            if (audio) row.addProperty("language", Json.text(m, "matching_field"));
            out.add(row);
        }
        return out;
    }

    static JsonArray sophonAudio(JsonObject data, JsonObject old) {
        JsonArray out = new JsonArray();
        JsonArray rows = sophonRows(data, true);
        Map<String, JsonArray> diffs = new LinkedHashMap<>();
        if (Dumps.sophonEra(old) && Json.object(old, "audio") != null) {
            for (JsonElement e : Dumps.oldDiffs(Json.object(old, "audio"))) {
                if (!e.isJsonObject()) continue;
                JsonObject row = e.getAsJsonObject();
                String lang = Json.text(row, "language");
                row.remove("language");
                diffs.computeIfAbsent(lang, k -> new JsonArray()).add(row);
            }
        }
        for (JsonElement e : rows) {
            JsonObject row = e.getAsJsonObject();
            String lang = Json.text(row, "language");
            row.remove("language");
            JsonObject pkg = new JsonObject();
            JsonArray full = new JsonArray();
            full.add(row);
            pkg.add("full", full);
            JsonArray diff = diffs.get(lang);
            if (diff != null && !diff.isEmpty()) pkg.add("diff", diff);
            JsonObject track = new JsonObject();
            track.addProperty("language", lang);
            track.add("package", pkg);
            out.add(track);
        }
        return out;
    }

    static boolean jsonHistory(Provider provider, Provider.Entry game, Descriptors.Descriptor descriptor, Path repoDir, Path from, int level, Map<String, String> flags) throws IOException {
        String name = flags.getOrDefault("from-name", game.biz());
        Map<String, JsonObject> oldByVersion = Dumps.sophonEraHistory(from.resolve(name + ".json"), game.biz());
        if (oldByVersion.isEmpty()) {
            System.err.println(game.biz() + ": no old history at " + from.resolve(name + ".json") + ", nothing ported");
            return false;
        }

        com.google.protobuf.DynamicMessage message = Manifests.render(provider, game);
        Descriptors.FieldDescriptor manifestField = descriptor.findFieldByName("game_manifest");
        if (manifestField == null || !message.hasField(manifestField)) {
            System.err.println(game.biz() + ": rendered manifest has no game_manifest, nothing ported");
            return false;
        }
        com.google.protobuf.DynamicMessage current = (com.google.protobuf.DynamicMessage) message.getField(manifestField);
        Descriptors.FieldDescriptor listField = current.getDescriptorForType().findFieldByName("version_list");
        String currentVersion = Json.text(Json.of(current).getAsJsonObject(), "latest_version");
        com.google.protobuf.DynamicMessage.Builder manifestBuilder = current.toBuilder();

        int ported = 0;
        int withDiffs = 0;
        for (Map.Entry<String, JsonObject> entry : oldByVersion.entrySet()) {
            if (entry.getKey().isEmpty() || entry.getKey().equals(currentVersion)) continue;
            JsonObject version = jsonVersion(entry.getKey(), entry.getValue());
            if (version == null) continue;
            if (flags.containsKey("hash-index")) fillIndexHashes(version, provider, game, entry.getKey(), flags.get("hash-index"));
            manifestBuilder.addRepeatedField(listField, Json.message(listField.getMessageType(), version));
            if (diffCount(version) > 0) withDiffs++;
            ported++;
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build();

        Path file = Manifests.file(repoDir, game);
        message = Manifests.appendPrevious(message, game, file, flags);
        message = ordered(descriptor, message);
        if (flags.containsKey("assume-sequence")) message = sequenced(descriptor, message);
        byte[] compressed = Encoder.compress(message.toByteArray(), level);
        Files.write(file, compressed);
        System.out.printf("%-18s %2d ported + 1 current, %d with diffs -> %s (%d bytes)%n", game.biz(), ported, withDiffs, file, compressed.length);
        return true;
    }

    static JsonObject jsonVersion(String version, JsonObject old) {
        JsonObject out = new JsonObject();
        out.addProperty("version", version);
        JsonObject pkg = new JsonObject();
        JsonArray full = Dumps.oldFulls(Json.object(old, "game"));
        if (!full.isEmpty()) pkg.add("full", full);
        JsonArray diff = Dumps.oldDiffs(Json.object(old, "game"));
        if (!diff.isEmpty()) pkg.add("diff", diff);
        if (!pkg.isEmpty()) out.add("game_package", pkg);

        JsonArray tracks = new JsonArray();
        JsonObject audio = Json.object(old, "audio");
        if (audio != null) {
            Map<String, JsonObject> byLanguage = new LinkedHashMap<>();
            for (String arm : new String[]{"full", "diff"}) {
                JsonArray rows = arm.equals("full") ? Dumps.oldFulls(audio) : Dumps.oldDiffs(audio);
                for (JsonElement e : rows) {
                    JsonObject row = e.getAsJsonObject();
                    String language = Json.text(row, "language");
                    row.remove("language");
                    JsonObject pack = byLanguage.computeIfAbsent(language, k -> new JsonObject());
                    if (!pack.has(arm)) pack.add(arm, new JsonArray());
                    pack.getAsJsonArray(arm).add(row);
                }
            }
            for (Map.Entry<String, JsonObject> e : byLanguage.entrySet()) {
                JsonObject track = new JsonObject();
                track.addProperty("language", e.getKey());
                track.add("package", e.getValue());
                tracks.add(track);
            }
        }
        if (!tracks.isEmpty()) out.add("audio_package", tracks);

        String base = Dumps.oldResourceBase(old);
        if (!base.isEmpty()) stampBase(out, base);

        String password = Dumps.oldArchivePassword(old);
        if (!password.isEmpty()) stampPassword(out, password);

        JsonObject assets = Dumps.oldAssets(old);
        if (assets != null) out.add("asset_info", assets);
        return out.size() > 1 ? out : null;
    }

    static boolean yostarVersions(Provider provider, Provider.Entry game, Descriptors.Descriptor descriptor, Path repoDir, int level, Map<String, String> flags) throws IOException {
        String wanted = flags.getOrDefault("versions", "");
        if (wanted.isBlank()) {
            System.err.println(game.biz() + ": --walk yostar needs --versions");
            return false;
        }
        Map<String, Object> config = provider.sourceConfig("file_list");
        Map<String, Object> index = provider.sourceConfig("zip_index");
        if (config.isEmpty() || index.isEmpty()) {
            System.err.println(game.biz() + ": provider " + provider.id() + " has no file_list and zip_index sources");
            return false;
        }
        String region = game.servers().getFirst().id();
        JsonElement source = provider.source("game").get(region);
        JsonElement cdns = provider.source("cdn").get(region);
        if (source == null || !source.isJsonObject()) {
            System.err.println(game.biz() + ": no game source to derive a file path from");
            return false;
        }
        String latest = Json.text(source, "game_latest_version");
        String path = Json.text(source, "game_latest_file_path");
        String cdn = Json.text(cdns, "primary_cdn");

        com.google.protobuf.DynamicMessage message = Manifests.render(provider, game);
        Descriptors.FieldDescriptor manifestField = descriptor.findFieldByName("game_manifest");
        com.google.protobuf.DynamicMessage current = (com.google.protobuf.DynamicMessage) message.getField(manifestField);
        Descriptors.FieldDescriptor listField = current.getDescriptorForType().findFieldByName("version_list");
        com.google.protobuf.DynamicMessage.Builder manifestBuilder = current.toBuilder();

        int added = 0;
        for (String version : Parser.list(wanted)) {
            if (version.equals(latest)) continue;
            String candidate = path.replace(latest, version);
            JsonObject answer;
            try {
                answer = provider.api().fetch("yostar_" + game.biz() + "_" + version, "config_json", config, game.vars(), Map.of("version", version, "file_path", candidate));
            } catch (RuntimeException e) {
                System.err.println(game.biz() + " " + version + ": config lookup failed: " + e.getMessage());
                continue;
            }
            String url = Json.text(answer, "data.url");
            if (url.isEmpty()) {
                System.err.println(game.biz() + " " + version + ": the api serves no index for it, skipped");
                continue;
            }
            JsonObject listing;
            try {
                listing = provider.api().fetch("yostar_index_" + game.biz() + "_" + version, "zip_index", index, game.vars(), Map.of("index_url", url));
            } catch (RuntimeException e) {
                System.err.println(game.biz() + " " + version + ": index unavailable: " + e.getMessage());
                continue;
            }
            long total = 0;
            for (JsonElement size : Json.select(listing, "file[*].size")) {
                if (size.isJsonPrimitive() && !size.getAsString().isEmpty()) total += Long.parseLong(size.getAsString());
            }
            JsonObject row = new JsonObject();
            row.addProperty("file_url", url);
            row.addProperty("compressed_size", Long.toString(total));
            row.addProperty("decompressed_size", Long.toString(total));
            String base = Json.text(listing, "source");
            if (!cdn.isEmpty() && !base.isEmpty()) row.addProperty("resource_base_url", cdn + base);
            JsonArray full = new JsonArray();
            full.add(row);
            JsonObject pkg = new JsonObject();
            pkg.add("full", full);
            JsonObject entry = new JsonObject();
            entry.addProperty("version", version);
            entry.add("game_package", pkg);
            manifestBuilder.addRepeatedField(listField, Json.message(listField.getMessageType(), entry));
            added++;
        }
        if (added == 0) {
            System.err.println(game.biz() + ": no version added");
            return false;
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build();
        Path file = Manifests.file(repoDir, game);
        message = Manifests.appendPrevious(message, game, file, flags);
        message = ordered(descriptor, message);
        byte[] compressed = Encoder.compress(message.toByteArray(), level);
        Files.write(file, compressed);
        System.out.printf("%-18s %2d pulled + 1 current -> %s (%d bytes)%n", game.biz(), added, file, compressed.length);
        return true;
    }

    static com.google.protobuf.DynamicMessage ordered(Descriptors.Descriptor descriptor, com.google.protobuf.DynamicMessage message) {
        Descriptors.FieldDescriptor manifestField = descriptor.findFieldByName("game_manifest");
        if (manifestField == null || !message.hasField(manifestField)) return message;
        com.google.protobuf.DynamicMessage game = (com.google.protobuf.DynamicMessage) message.getField(manifestField);
        Descriptors.FieldDescriptor listField = game.getDescriptorForType().findFieldByName("version_list");
        if (listField == null || game.getRepeatedFieldCount(listField) < 2) return message;
        Descriptors.FieldDescriptor versionField = listField.getMessageType().findFieldByName("version");

        List<Object> entries = new ArrayList<>();
        for (int i = 0; i < game.getRepeatedFieldCount(listField); i++) entries.add(game.getRepeatedField(listField, i));
        entries.sort((left, right) -> Parser.version(String.valueOf(((com.google.protobuf.Message) right).getField(versionField))).compareTo(Parser.version(String.valueOf(((com.google.protobuf.Message) left).getField(versionField)))));

        com.google.protobuf.DynamicMessage.Builder builder = game.toBuilder().clearField(listField);
        for (Object entry : entries) builder.addRepeatedField(listField, entry);
        return message.toBuilder().setField(manifestField, builder.build()).build();
    }

    static com.google.protobuf.DynamicMessage sequenced(Descriptors.Descriptor descriptor, com.google.protobuf.DynamicMessage message) {
        Descriptors.FieldDescriptor manifestField = descriptor.findFieldByName("game_manifest");
        if (manifestField == null || !message.hasField(manifestField)) return message;
        com.google.protobuf.DynamicMessage manifest = (com.google.protobuf.DynamicMessage) message.getField(manifestField);
        Descriptors.FieldDescriptor listField = manifest.getDescriptorForType().findFieldByName("version_list");
        if (listField == null || manifest.getRepeatedFieldCount(listField) < 2) return message;
        Descriptors.FieldDescriptor sequenceField = listField.getMessageType().findFieldByName("build_sequence");
        if (sequenceField == null) return message;

        com.google.protobuf.DynamicMessage first = (com.google.protobuf.DynamicMessage) manifest.getRepeatedField(listField, 0);
        long latest;
        try {
            latest = Long.parseLong((String) first.getField(sequenceField));
        } catch (NumberFormatException e) {
            System.err.println("--assume-sequence: the current entry reports no build sequence, left alone");
            return message;
        }
        com.google.protobuf.DynamicMessage.Builder manifestBuilder = manifest.toBuilder();
        for (int i = 1; i < manifestBuilder.getRepeatedFieldCount(listField); i++) {
            com.google.protobuf.DynamicMessage entry = (com.google.protobuf.DynamicMessage) manifestBuilder.getRepeatedField(listField, i);
            if (!((String) entry.getField(sequenceField)).isEmpty()) continue;
            long sequence = latest - i;
            if (sequence < 1) break;
            manifestBuilder.setRepeatedField(listField, i, entry.toBuilder().setField(sequenceField, Long.toString(sequence)).build());
        }
        return message.toBuilder().setField(manifestField, manifestBuilder.build()).build();
    }

    static void stampScenario(JsonObject version, String scenario) {
        for (String rows : ALL_ROWS) {
            for (JsonElement row : Json.select(version, rows)) {
                JsonArray list = new JsonArray();
                list.add(scenario);
                row.getAsJsonObject().add("scenarios", list);
            }
        }
    }

    static void stampBase(JsonObject version, String base) {
        for (String rows : List.of("game_package.full[*]", "game_package.diff[*]")) {
            for (JsonElement row : Json.select(version, rows)) {
                if (Json.text(row, "resource_base_url").isEmpty()) row.getAsJsonObject().addProperty("resource_base_url", base);
            }
        }
    }

    static void stampPassword(JsonObject version, String password) {
        for (JsonElement row : Json.select(version, "game_package.diff[*]")) row.getAsJsonObject().addProperty("archive_password", password);
    }

    static int diffCount(JsonObject version) {
        int total = 0;
        for (String rows : DIFF_ROWS) total += Json.select(version, rows).size();
        return total;
    }

    static JsonArray releases(Provider provider, Provider.Entry game, int pages, List<String> wanted) {
        Map<String, String> vars = game.vars();
        List<String> repos = new ArrayList<>();
        repos.add(vars.getOrDefault("repo", ""));
        repos.addAll(Parser.list(vars.getOrDefault("legacy_repos", "")));

        List<String> outstanding = new ArrayList<>();
        for (String want : wanted) outstanding.add(want.toLowerCase());

        Map<String, JsonElement> byVersion = new LinkedHashMap<>();
        for (String repo : repos) {
            if (repo.isEmpty() || outstanding.isEmpty()) continue;
            for (int page = 1; page <= pages; page++) {
                Map<String, Object> endpoint = Map.of("url", vars.getOrDefault("api", "https://api.github.com") + "/repos/" + repo + "/releases?per_page=100&page=" + page);
                JsonElement body;
                try {
                    body = provider.api().fetchElement(repo.replace('/', '_') + "_p" + page, "releases", endpoint, vars, Map.of());
                } catch (Api.ApiException e) {
                    System.err.println("warn: " + repo + " page " + page + ": " + e.getMessage());
                    break;
                }
                if (!body.isJsonArray() || body.getAsJsonArray().isEmpty()) break;
                for (JsonElement release : body.getAsJsonArray()) {
                    String version = versionOf(release, vars);
                    if (version.isEmpty()) continue;
                    if (byVersion.putIfAbsent(version.toLowerCase(), release) == null) outstanding.remove(version.toLowerCase());
                }
                if (outstanding.isEmpty()) break;
            }
        }

        JsonArray out = new JsonArray();
        for (String want : wanted) {
            JsonElement release = byVersion.get(want.toLowerCase());
            if (release == null) {
                System.err.println("warn: " + game.biz() + " " + want + ": no release upstream, skipped");
                continue;
            }
            out.add(release);
        }
        return out;
    }

    static void reportGaps(JsonArray releases, Map<String, String> vars, String biz) {
        for (String arch : List.of("x86_64", "aarch64")) {
            String assetNeedle = vars.getOrDefault(arch + "_asset", "");
            String validationNeedle = vars.getOrDefault(arch + "_validation", "");
            if (assetNeedle.isEmpty()) continue;

            for (JsonElement release : releases) {
                String version = versionOf(release, vars);
                JsonElement archive = Eval.first("assets[name~=" + assetNeedle + "]", release);
                JsonElement validation = validationNeedle.isEmpty() ? null : Eval.first("assets[name~=" + validationNeedle + "]", release);
                if (archive == null) continue;
                List<String> gaps = new ArrayList<>();
                if (hasDigest(archive)) gaps.add("archive_hash");
                if (validation == null) gaps.add("validation_file_url");
                else if (hasDigest(validation)) gaps.add("validation_file_hash");
                if (!gaps.isEmpty()) System.err.println("gap: " + biz + " " + version + " " + arch + ": " + String.join(", ", gaps));
            }
        }
    }

    static boolean hasDigest(JsonElement asset) {
        return Json.text(asset, "digest").isEmpty();
    }

    static String versionOf(JsonElement release, Map<String, String> vars) {
        String needle = vars.getOrDefault("x86_64_asset", "");
        if (needle.isEmpty() || !release.isJsonObject()) return "";
        JsonElement asset = Eval.first("assets[name~=" + needle + "]", release);
        if (asset == null || !asset.isJsonObject()) return "";

        String name = Json.text(asset, "name");
        return Generator.extract(vars.getOrDefault("version_pattern", ".*"), vars.getOrDefault("version_template", "$0"), name);
    }

    static void fillIndexHashes(JsonObject version, Provider provider, Provider.Entry game, String tag, String dir) {
        String agent = Yml.string(Yml.map(provider.yml(), "http"), "user_agent", "mobius/1.0");
        for (String arm : new String[]{"full", "diff"}) {
            int index = 0;
            for (JsonElement element : Json.select(version, "game_package." + arm + "[*]")) {
                JsonObject row = element.getAsJsonObject();
                index++;
                if (!Json.text(row, "file_hash").isEmpty() || Json.text(row, "file_url").isEmpty()) continue;
                String name = game.biz() + "-" + tag + "-" + arm + index + ".json";
                String md5 = md5Of(Json.text(row, "file_url"), agent, Path.of(dir).resolve(name));
                if (md5.isEmpty()) continue;
                row.addProperty("file_hash", "md5:" + md5);
                System.out.println("  hashed " + tag + " " + arm + " " + md5);
            }
        }
    }

    static String md5Of(String url, String agent, Path save) {
        try {
            Files.createDirectories(save.getParent());
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).header("User-Agent", agent).timeout(java.time.Duration.ofMinutes(5)).build();
            java.net.http.HttpResponse<Path> response = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NORMAL).build().send(request, java.net.http.HttpResponse.BodyHandlers.ofFile(save));
            if (response.statusCode() / 100 != 2) {
                System.err.println(url + ": http " + response.statusCode() + ", hash left empty");
                return "";
            }
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("MD5");
            try (java.io.InputStream stream = Files.newInputStream(save)) {
                byte[] buffer = new byte[1 << 16];
                for (int read; (read = stream.read(buffer)) > 0; ) digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            return hex.toString();
        } catch (Exception e) {
            System.err.println(url + ": " + e.getMessage() + ", hash left empty");
            return "";
        }
    }
}
