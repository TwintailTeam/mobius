package app.twintaillauncher.mobius.manifest

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.lang.Parser
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

object Repository {
    fun write(config: Config, id: String, outDir: Path, entries: List<Map<String, Any?>>, merge: Boolean) {
        val meta = config.repository(id)
        val manifests = entries.map { it["manifest"] }
        val entryTemplate = Yml.map(meta, "entry")
        val groupBy = Yml.string(meta, "group_by", null)
        val rendered = ArrayList<Any?>()

        if (groupBy == null) {
            for (entry in entries) rendered.add(render(entryTemplate, entry))
        } else {
            val groups = LinkedHashMap<String, MutableList<Map<String, Any?>>>()
            for (entry in entries) groups.getOrPut(entry[groupBy].toString()) { ArrayList() }.add(entry)
            val groupTemplate = Yml.map(meta, "group")
            val nameField = templateField(groupTemplate, "@name")
            for ((key, members) in groups) {
                val global = members.firstOrNull { it["region"] == "global" }
                val vars = LinkedHashMap(global ?: members.first())
                vars["key"] = key
                vars["members"] = members.map { render(entryTemplate, it) }
                val node = render(groupTemplate, vars)
                @Suppress("UNCHECKED_CAST")
                if (merge && global == null && nameField != null && node is MutableMap<*, *>) (node as MutableMap<String, Any?>).remove(nameField)
                rendered.add(node)
            }
        }

        val vars = linkedMapOf<String, Any?>("manifests" to manifests, "entries" to rendered)
        var fresh = Gson().toJsonTree(render(Yml.map(meta, "output"), vars))

        val file = outDir.resolve("repository.json")
        if (merge && Files.exists(file)) {
            val existing = JsonParser.parseString(Files.readString(file))
            if (existing.isJsonObject && fresh.isJsonObject) fresh = mergeObject(existing.asJsonObject, fresh.asJsonObject)
        }
        if (fresh.isJsonObject) prune(fresh.asJsonObject, outDir, meta)
        if (fresh.isJsonObject) order(fresh.asJsonObject, meta)
        Files.writeString(file, GsonBuilder().setPrettyPrinting().create().toJson(fresh) + "\n")
        val wroteEntries = counted(fresh, templateField(Yml.map(meta, "output"), "@entries"), rendered.size)
        val wroteManifests = counted(fresh, templateField(Yml.map(meta, "output"), "@manifests"), manifests.size)
        println("wrote $file  ($wroteEntries entries, $wroteManifests manifests" + if (merge) ", ${rendered.size} from this run)" else ")")
    }

    private fun render(template: Any?, vars: Map<String, Any?>): Any? = when (template) {
        is String if template.startsWith("@") -> Eval.first(Parser.value(template), Values(vars))
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((key, value) in template) render(value, vars)?.let { out[key as String] = it }
            out
        }
        is List<*> -> template.mapNotNull { render(it, vars) }.toMutableList()
        else -> template
    }

    private class Values(private val vars: Map<String, Any?>) : Eval.Scope {
        override fun hasSource(name: String) = false

        override fun source(name: String): JsonElement? = null

        override fun current(): JsonElement? = null

        override fun context(name: String): JsonElement? = if (name in vars) Eval.json(vars[name]) else null
    }

    private fun prune(document: JsonObject, outDir: Path, meta: Map<String, Any?>) {
        for (e in document.entrySet()) {
            if (!e.value.isJsonArray) continue
            val kept = JsonArray()
            for (item in e.value.asJsonArray) {
                val manifest = item.isJsonPrimitive && item.asString.endsWith(".ttm")
                if (manifest && !Files.exists(outDir.resolve(item.asString))) continue
                kept.add(item)
            }
            e.setValue(kept)
        }

        val entriesField = templateField(Yml.map(meta, "output"), "@entries") ?: return
        val idField = templateField(Yml.map(meta, "entry"), "@id") ?: return
        val entries = document.get(entriesField)
        if (entries == null || !entries.isJsonArray) return
        val membersField = templateField(Yml.map(meta, "group"), "@members")

        val keptEntries = JsonArray()
        for (item in entries.asJsonArray) {
            if (!item.isJsonObject) {
                keptEntries.add(item)
                continue
            }
            val entry = item.asJsonObject
            if (membersField == null) {
                if (!missing(entry, idField, outDir)) keptEntries.add(entry)
                continue
            }
            val members = entry.get(membersField)
            if (members == null || !members.isJsonArray) {
                keptEntries.add(entry)
                continue
            }
            val keptMembers = JsonArray()
            for (member in members.asJsonArray) {
                if (member.isJsonObject && missing(member.asJsonObject, idField, outDir)) continue
                keptMembers.add(member)
            }
            if (keptMembers.isEmpty) continue
            entry.add(membersField, keptMembers)
            keptEntries.add(entry)
        }
        document.add(entriesField, keptEntries)
    }

    private fun order(document: JsonObject, meta: Map<String, Any?>) {
        val order = Yml.list(meta, "order").map { it.toString() }
        if (order.isEmpty()) return
        val output = Yml.map(meta, "output")
        val group = Yml.map(meta, "group")
        val idField = templateField(Yml.map(meta, "entry"), "@id") ?: return
        val keyField = templateField(group, "@key") ?: idField
        val membersField = templateField(group, "@members")
        val entriesField = templateField(output, "@entries") ?: return
        val entries = document.get(entriesField)
        if (entries == null || !entries.isJsonArray) return

        val sorted = entries.asJsonArray.sortedBy { rank(text(it, keyField)?.let { k -> order.indexOf(k) } ?: -1, order.size) }
        document.add(entriesField, JsonArray().apply { sorted.forEach { add(it) } })

        val ids = ArrayList<String>()
        for (entry in sorted) {
            val members = membersField?.let { if (entry.isJsonObject) entry.asJsonObject.get(it) else null }
            if (members != null && members.isJsonArray) members.asJsonArray.forEach { m -> text(m, idField)?.let { ids.add(it) } }
            else text(entry, idField)?.let { ids.add(it) }
        }
        val manifestsField = templateField(output, "@manifests") ?: return
        val manifests = document.get(manifestsField)
        if (manifests == null || !manifests.isJsonArray) return
        val sortedManifests = manifests.asJsonArray.sortedBy { rank(if (it.isJsonPrimitive) ids.indexOf(it.asString.removeSuffix(".ttm")) else -1, ids.size) }
        document.add(manifestsField, JsonArray().apply { sortedManifests.forEach { add(it) } })
    }

    private fun rank(at: Int, last: Int): Int = if (at < 0) last else at

    private fun text(element: JsonElement, field: String): String? {
        if (!element.isJsonObject) return null
        val value = element.asJsonObject.get(field)
        return if (value != null && value.isJsonPrimitive) value.asString else null
    }

    private fun counted(document: JsonElement, field: String?, fallback: Int): Int {
        if (field == null || !document.isJsonObject) return fallback
        val value = document.asJsonObject.get(field)
        return if (value != null && value.isJsonArray) value.asJsonArray.size() else fallback
    }

    private fun missing(obj: JsonObject, idField: String, outDir: Path): Boolean {
        val id = obj.get(idField)
        if (id == null || !id.isJsonPrimitive) return false
        return !Files.exists(outDir.resolve(id.asString + ".ttm"))
    }

    private fun templateField(template: Map<String, Any?>, token: String): String? = template.entries.firstOrNull { it.value == token }?.key

    private fun mergeObject(existing: JsonObject, fresh: JsonObject): JsonObject {
        val out = existing.deepCopy()
        for ((key, value) in fresh.entrySet()) {
            val was = out.get(key)
            when {
                was != null && was.isJsonArray && value.isJsonArray -> out.add(key, mergeArray(was.asJsonArray, value.asJsonArray))
                was != null && was.isJsonObject && value.isJsonObject -> out.add(key, mergeObject(was.asJsonObject, value.asJsonObject))
                else -> out.add(key, value)
            }
        }
        return out
    }

    private fun mergeArray(existing: JsonArray, fresh: JsonArray): JsonArray {
        val out = JsonArray()
        val keys = ArrayList<String>()
        for (e in existing) {
            out.add(e)
            keys.add(identity(e))
        }
        for (e in fresh) {
            val at = keys.indexOf(identity(e))
            when {
                at < 0 -> {
                    out.add(e)
                    keys.add(identity(e))
                }
                e.isJsonObject && out.get(at).isJsonObject -> out.set(at, mergeObject(out.get(at).asJsonObject, e.asJsonObject))
                else -> out.set(at, e)
            }
        }
        return out
    }

    private fun identity(element: JsonElement): String {
        if (!element.isJsonObject) return element.toString()
        val obj = element.asJsonObject
        for (key in listOf("id", "key", "display_name", "name")) {
            val value = obj.get(key)
            if (value != null && value.isJsonPrimitive) return key + "=" + value.asString
        }
        return obj.toString()
    }
}
