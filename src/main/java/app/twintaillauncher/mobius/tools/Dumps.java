package app.twintaillauncher.mobius.tools;

import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.manifest.Json;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Dumps {
    private Dumps() { }

    public static final java.util.regex.Pattern SOPHON_MANIFEST = java.util.regex.Pattern.compile("^manifest_[0-9a-f]+_([0-9a-f]{32})$");

    public static String dumpHash(JsonObject old) {
        String hash = Json.text(old, "file_hash");
        if (!hash.isEmpty()) return hash.contains(":") ? hash : "md5:" + hash;
        String url = Json.text(old, "file_url");
        java.util.regex.Matcher match = SOPHON_MANIFEST.matcher(url.substring(url.lastIndexOf('/') + 1));
        return match.matches() ? "md5:" + match.group(1) : "";
    }

    public static JsonArray oldFulls(JsonObject section) {
        JsonArray out = new JsonArray();
        for (JsonElement e : Json.select(section, "full[*]")) {
            if (!e.isJsonObject()) continue;
            JsonObject old = e.getAsJsonObject();
            JsonObject row = new JsonObject();
            row.addProperty("file_url", Json.text(old, "file_url"));
            String hash = dumpHash(old);
            if (!hash.isEmpty()) row.addProperty("file_hash", hash);
            row.addProperty("compressed_size", Json.text(old, "compressed_size"));
            row.addProperty("decompressed_size", Json.text(old, "decompressed_size"));
            optional(row, "resource_base_url", Json.text(old, "file_path"));
            optional(row, "language", Json.text(old, "language"));
            out.add(row);
        }
        return out;
    }

    public static JsonArray oldDiffs(JsonObject section) {
        JsonArray out = new JsonArray();
        for (JsonElement e : Json.select(section, "diff[*]")) {
            if (!e.isJsonObject()) continue;
            JsonObject old = e.getAsJsonObject();
            JsonObject row = new JsonObject();
            row.addProperty("file_url", Json.text(old, "file_url"));
            row.addProperty("file_hash", dumpHash(old));
            row.addProperty("compressed_size", Json.text(old, "compressed_size"));
            row.addProperty("decompressed_size", Json.text(old, "decompressed_size"));
            row.addProperty("from_version", Json.text(old, "original_version"));
            optional(row, "resource_base_url", Json.text(old, "file_path"));
            optional(row, "language", Json.text(old, "language"));
            out.add(row);
        }
        return out;
    }

    private static void optional(JsonObject row, String key, String value) {
        if (!value.isEmpty()) row.addProperty(key, value);
    }

    public static JsonObject oldAssets(JsonObject old) {
        JsonObject out = new JsonObject();
        optional(out, "game_icon_url", Json.text(old, "assets.game_icon"));
        optional(out, "game_background_url", Json.text(old, "assets.game_background"));
        optional(out, "game_live_background_url", Json.text(old, "assets.game_live_background"));
        return out.isEmpty() ? null : out;
    }

    public static String oldResourceBase(JsonObject old) {
        return Json.text(old, "metadata.res_list_url");
    }

    public static String oldArchivePassword(JsonObject old) {
        String value = Json.text(old, "metadata.diff_list_url.game");
        return value.startsWith("http") ? "" : value;
    }

    public static Map<String, JsonObject> sophonEraHistory(Path json, String biz) throws IOException {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(json)) return out;
        JsonObject old;
        try {
            old = new Gson().fromJson(Files.readString(json), JsonObject.class);
        } catch (RuntimeException e) {
            System.err.println(json + ": not a json manifest, no diffs ported for " + biz);
            return out;
        }
        if (old == null || !Eval.test("game_versions exists", new Eval.Element(old)) || !old.get("game_versions").isJsonArray()) {
            System.err.println(json + ": no 'game_versions' array, no diffs ported for " + biz);
            return out;
        }
        for (JsonElement e : Json.select(old, "game_versions[*]")) {
            if (e.isJsonObject() && Json.object(e, "metadata") != null) out.put(Json.text(e, "metadata.version"), e.getAsJsonObject());
        }
        return out;
    }

    public static boolean sophonEra(JsonObject old) {
        return old != null && Eval.test("metadata.download_mode == 'DOWNLOAD_MODE_CHUNK'", new Eval.Element(old));
    }
}
