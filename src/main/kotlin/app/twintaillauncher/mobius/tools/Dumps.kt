package app.twintaillauncher.mobius.tools

import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.manifest.Json
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Pattern

object Dumps {
    private val SOPHON_MANIFEST: Pattern = Pattern.compile("^manifest_[0-9a-f]+_([0-9a-f]{32})$")

    fun dumpHash(old: JsonObject): String {
        val hash = Json.text(old, "file_hash")
        if (hash.isNotEmpty()) return if (':' in hash) hash else "md5:$hash"
        val url = Json.text(old, "file_url")
        val match = SOPHON_MANIFEST.matcher(url.substringAfterLast('/'))
        return if (match.matches()) "md5:" + match.group(1) else ""
    }

    fun oldFulls(section: JsonObject?): JsonArray {
        val out = JsonArray()
        for (e in Json.select(section, "full[*]")) {
            if (!e.isJsonObject) continue
            val old = e.asJsonObject
            val row = JsonObject()
            row.addProperty("file_url", Json.text(old, "file_url"))
            val hash = dumpHash(old)
            if (hash.isNotEmpty()) row.addProperty("file_hash", hash)
            row.addProperty("compressed_size", Json.text(old, "compressed_size"))
            row.addProperty("decompressed_size", Json.text(old, "decompressed_size"))
            optional(row, "resource_base_url", Json.text(old, "file_path"))
            optional(row, "language", Json.text(old, "language"))
            out.add(row)
        }
        return out
    }

    fun oldDiffs(section: JsonObject?): JsonArray {
        val out = JsonArray()
        for (e in Json.select(section, "diff[*]")) {
            if (!e.isJsonObject) continue
            val old = e.asJsonObject
            val row = JsonObject()
            row.addProperty("file_url", Json.text(old, "file_url"))
            row.addProperty("file_hash", dumpHash(old))
            row.addProperty("compressed_size", Json.text(old, "compressed_size"))
            row.addProperty("decompressed_size", Json.text(old, "decompressed_size"))
            row.addProperty("from_version", Json.text(old, "original_version"))
            optional(row, "resource_base_url", Json.text(old, "file_path"))
            optional(row, "language", Json.text(old, "language"))
            out.add(row)
        }
        return out
    }

    private fun optional(row: JsonObject, key: String, value: String) {
        if (value.isNotEmpty()) row.addProperty(key, value)
    }

    fun oldAssets(old: JsonObject?): JsonObject? {
        val out = JsonObject()
        optional(out, "game_icon_url", Json.text(old, "assets.game_icon"))
        optional(out, "game_background_url", Json.text(old, "assets.game_background"))
        optional(out, "game_live_background_url", Json.text(old, "assets.game_live_background"))
        return if (out.isEmpty) null else out
    }

    fun oldResourceBase(old: JsonObject?): String = Json.text(old, "metadata.res_list_url")

    fun oldArchivePassword(old: JsonObject?): String {
        val value = Json.text(old, "metadata.diff_list_url.game")
        return if (value.startsWith("http")) "" else value
    }

    fun sophonEraHistory(json: Path, biz: String): Map<String, JsonObject> {
        val out = LinkedHashMap<String, JsonObject>()
        if (!Files.isRegularFile(json)) return out
        val old = try {
            Gson().fromJson(Files.readString(json), JsonObject::class.java)
        } catch (_: RuntimeException) {
            System.err.println("$json: not a json manifest, no diffs ported for $biz")
            return out
        }
        if (old == null || !Eval.test("game_versions exists", Eval.Element(old)) || !old.get("game_versions").isJsonArray) {
            System.err.println("$json: no 'game_versions' array, no diffs ported for $biz")
            return out
        }
        for (e in Json.select(old, "game_versions[*]")) {
            if (e.isJsonObject && Json.obj(e, "metadata") != null) out[Json.text(e, "metadata.version")] = e.asJsonObject
        }
        return out
    }

    fun sophonEra(old: JsonObject?): Boolean = old != null && Eval.test("metadata.download_mode == 'DOWNLOAD_MODE_CHUNK'", Eval.Element(old))
}
