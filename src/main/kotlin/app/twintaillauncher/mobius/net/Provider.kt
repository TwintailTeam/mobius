package app.twintaillauncher.mobius.net

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.lang.Parser
import app.twintaillauncher.mobius.manifest.Schema
import app.twintaillauncher.mobius.manifest.javaTrim
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore

class Provider private constructor(
    private val config: Config,
    private val name: String,
    private val regionId: String,
    private val regionName: String,
    private val yml: Map<String, Any?>,
    private val api: Api,
) {
    private val vars = LinkedHashMap<String, String>()
    private val sources = LinkedHashMap<String, MutableMap<String, JsonElement>>()
    private val entries = ArrayList<Entry>()
    private val statics = LinkedHashMap<String, Map<String, Any?>>()
    private val staticJson = LinkedHashMap<String, JsonElement>()
    private lateinit var schema: Map<String, Any?>

    @JvmRecord
    data class Server(val id: String, val code: String, val name: String, val description: String, val fields: Map<String, String>) {
        fun json(): JsonObject {
            val out = JsonObject()
            out.addProperty("id", id)
            if (code.isNotEmpty()) out.addProperty("code", code)
            if (name.isNotEmpty()) out.addProperty("name", name)
            if (description.isNotEmpty()) out.addProperty("description", description)
            for ((key, value) in fields) out.add(key, JsonPrimitive(value))
            return out
        }
    }

    @JvmRecord
    data class Entry(val key: String, val biz: String, val primaryId: String, val status: String, val repository: String, val servers: List<Server>, val vars: Map<String, String>) {
        fun file(dir: Path): Path = dir.resolve("$biz.ttm")
    }

    inner class Scope(private val game: Entry, private val server: Server) : Eval.Scope {
        override fun hasSource(name: String) = name in sources

        override fun source(name: String): JsonElement? = sources[name]!![server.id]

        override fun current(): JsonElement? = null

        override fun context(name: String): JsonElement? = this@Provider.context(name, game, server)
    }

    private fun index(perServer: Boolean) {
        for ((sourceName, raw) in Yml.map(yml, "sources")) {
            val source = Yml.asMap(raw)
            Yml.allow(source, "source $sourceName", SOURCE_KEYS)
            if (!Yml.bool(source, "enabled", true)) continue
            val shared = "key" in source
            if (shared == perServer) continue
            if ("url" !in source) throw Config.ConfigException("${Yml.where(source)}: source $sourceName needs a url")
            sources[sourceName] = if (shared) indexShared(sourceName, source) else indexPerServer(sourceName, source)
        }
    }

    private fun indexShared(sourceName: String, source: Map<String, Any?>): MutableMap<String, JsonElement> {
        Api.check(sourceName, source, vars)
        val body = api.fetch(sourceName, sourceName, source, vars, emptyMap())
        val key = Yml.string(source, "key", "")!!
        val byId = LinkedHashMap<String, JsonElement>()
        for (element in root(source, body)) {
            val k = Eval.first(key, element)
            if (k == null || !k.isJsonPrimitive) continue
            byId.putIfAbsent(k.asString, element)
        }
        return byId
    }

    private fun indexPerServer(sourceName: String, source: Map<String, Any?>): MutableMap<String, JsonElement> {
        if (Yml.map(source, "probe").isNotEmpty()) return indexProbe(sourceName, source)
        val optional = !Yml.bool(source, "required", false)
        val only = Yml.stringList(source, "entries")

        val owners = ArrayList<Entry>()
        val targets = ArrayList<Server>()
        val binds = ArrayList<Map<String, String>>()
        for (game in entries) {
            if (only.isNotEmpty() && game.key !in only) continue
            for (server in game.servers) {
                val bound = bind(source, game, server) ?: continue
                Api.check(sourceName, source, bound)
                owners.add(game)
                targets.add(server)
                binds.add(bound)
            }
        }

        val byId = LinkedHashMap<String, JsonElement>()
        val limit = Semaphore(maxOf(1, Yml.integer(source, "concurrency", 8)))
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val futures = targets.indices.map { i ->
                pool.submit<JsonObject> {
                    limit.acquire()
                    try {
                        api.fetch(sourceName + "_" + targets[i].id, sourceName, source, binds[i], emptyMap())
                    } finally {
                        limit.release()
                    }
                }
            }
            for ((i, future) in futures.withIndex()) {
                try {
                    val found = root(source, future.get())
                    if (found.isNotEmpty()) byId[targets[i].id] = found.first()
                } catch (e: ExecutionException) {
                    val cause = e.cause!!
                    if (!optional) throw cause as? Api.ApiException ?: Api.ApiException("$sourceName: ${cause.message}")
                    System.err.println("warn: $sourceName unavailable for ${owners[i].biz}/${targets[i].id}: ${cause.message}")
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return byId
    }

    private fun bind(source: Map<String, Any?>, game: Entry, server: Server): Map<String, String>? {
        val scope = Scope(game, server)
        val condition = source["when"]
        if (condition != null && !Eval.test(Parser.expand(condition.toString(), game.vars), scope)) return null
        val bound = LinkedHashMap(game.vars)
        for ((key, expression) in Yml.map(source, "params")) {
            val value = Eval.text(Parser.value(Parser.expand(expression.toString(), game.vars)!!), scope)
            if (value.isEmpty()) return null
            bound[key] = value
        }
        return bound
    }

    private fun indexProbe(sourceName: String, source: Map<String, Any?>): MutableMap<String, JsonElement> {
        val probe = Yml.map(source, "probe")
        Yml.allow(probe, "source $sourceName probe", PROBE_KEYS)
        val param = Yml.required(probe, "vary", "probe")
        val from = Yml.required(probe, "from", "probe")
        val attempts = Yml.integer(probe, "attempts", 12)
        val wrap = Yml.integer(probe, "wrap", 9)
        val walk = Yml.string(probe, "walk", "down")!!
        val lines = Yml.integer(probe, "lines", 1)
        val stopAfter = Yml.integer(probe, "stop_after", 0)
        val patch = Yml.integer(probe, "patch", -1)
        val concurrency = maxOf(1, Yml.integer(probe, "concurrency", 8))
        val keep = Yml.string(probe, "filter", "")
        val only = Yml.stringList(source, "entries")

        val byId = LinkedHashMap<String, JsonElement>()
        for (game in entries) {
            if (only.isNotEmpty() && game.key !in only) continue
            for (server in game.servers) {
                val start = Eval.text(Parser.value(Parser.expand(from, game.vars)!!), Scope(game, server))
                if (start.isEmpty()) continue
                val fixed = bind(source, game, server) ?: continue
                val sample = LinkedHashMap(fixed)
                sample[param] = start
                Api.check(sourceName, source, sample)

                val kept = JsonArray()
                for (line in candidates(walk, start, attempts, wrap, lines, patch)) {
                    for (body in fetchParallel(sourceName, source, server, fixed, param, line, concurrency)) {
                        if (!Eval.test(keep, Eval.Element(body))) continue
                        kept.add(body)
                        if (stopAfter > 0 && kept.size() >= stopAfter) break
                    }
                    if (stopAfter > 0 && kept.size() >= stopAfter) break
                }
                if (!kept.isEmpty) byId[server.id] = kept
            }
        }
        return byId
    }

    private fun fetchParallel(sourceName: String, source: Map<String, Any?>, server: Server, fixed: Map<String, String>, param: String, line: List<String>, concurrency: Int): List<JsonObject> {
        val answers = ArrayList<JsonObject>()
        val limit = Semaphore(concurrency)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val futures: List<Future<JsonObject>> = line.map { candidate ->
                val bound = LinkedHashMap(fixed)
                bound[param] = candidate
                pool.submit<JsonObject> {
                    limit.acquire()
                    try {
                        api.fetch(sourceName + "_" + server.id + "_" + candidate, sourceName, source, bound, emptyMap())
                    } finally {
                        limit.release()
                    }
                }
            }
            for (future in futures) {
                try {
                    answers.add(future.get())
                } catch (_: ExecutionException) {
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return answers
    }

    private fun discover() {
        val catalog = Yml.map(yml, "catalog")
        when (val mode = Yml.required(catalog, "mode", "catalog")) {
            "static" -> discoverStatic(catalog)
            "dynamic" -> discoverDynamic(catalog)
            else -> throw Config.ConfigException("${Yml.where(catalog, "mode")}: catalog mode must be static or dynamic, got '$mode'")
        }
    }

    private fun discoverStatic(catalog: Map<String, Any?>) {
        Yml.allow(catalog, "catalog (static)", STATIC_CATALOG_KEYS)
        for ((key, raw) in Yml.map(catalog, "entries")) {
            val game = Yml.asMap(raw)
            Yml.allow(game, "catalog entry $key", STATIC_ENTRY_KEYS)
            if (!Yml.bool(game, "enabled", true)) continue
            var here: Map<String, Any?> = emptyMap()
            val gameRegions = Yml.map(game, "regions")
            if (gameRegions.isNotEmpty()) {
                if (regionId !in gameRegions) continue
                here = Yml.asMap(gameRegions[regionId])
                Yml.allow(here, "catalog entry $key region $regionId", ENTRY_REGION_KEYS)
                if (!Yml.bool(here, "enabled", true)) continue
            }
            val entryVars = entryVars(key, game, here)
            val biz = Parser.expand(Yml.string(game, "biz", Yml.string(catalog, "biz", "\${entry}_\${region}")), entryVars)!!
            entryVars["biz"] = biz
            val repository = Yml.string(game, "repository", repository(yml))!!
            entries.add(Entry(key, biz, key, Yml.string(game, "status", "available")!!, repository, listOf(Server(key, "", "", "", emptyMap())), entryVars))
        }
        if (entries.isEmpty()) System.err.println("warn: provider ${id()} publishes nothing in region $regionId")
    }

    private fun entryVars(key: String, game: Map<String, Any?>, here: Map<String, Any?>): MutableMap<String, String> {
        val out = LinkedHashMap(vars)
        out["entry"] = key
        for ((name, value) in Yml.map(game, "vars")) out[name] = value.toString()
        for ((name, value) in Yml.map(here, "vars")) out[name] = value.toString()
        return Parser.resolve(out)
    }

    private fun discoverDynamic(catalog: Map<String, Any?>) {
        Yml.allow(catalog, "catalog (dynamic)", DYNAMIC_CATALOG_KEYS)
        val from = Yml.required(catalog, "from", "catalog")
        val biz = Parser.value(Yml.string(catalog, "biz", "biz")!!)
        val status = Yml.map(catalog, "status")
        Yml.allow(status, "catalog status", STATUS_KEYS)
        val servers = Yml.map(catalog, "servers")
        val declared = Yml.map(catalog, "entries")

        for ((primaryId, value) in source(from)) {
            val element = Eval.Element(value)
            val gameBiz = Eval.text(biz, element).ifEmpty { primaryId }
            val key = gameBiz.removeSuffix("_$regionId")
            val game = Yml.asMap(declared[key])
            Yml.allow(game, "catalog entry $key", DYNAMIC_ENTRY_KEYS)
            if (!Yml.bool(game, "enabled", true)) continue

            val found = ArrayList<Server>()
            if (servers.isNotEmpty()) {
                for (server in Eval.values(Parser.value(Yml.required(servers, "each", "catalog servers")), element)) {
                    val at = Eval.Element(server)
                    val id = Eval.text(Parser.value(Yml.required(servers, "id", "catalog servers")), at).javaTrim()
                    if (id.isEmpty()) continue
                    val fields = LinkedHashMap<String, String>()
                    for ((name, expression) in servers) {
                        if (name in SERVER_BUILTINS) continue
                        val text = Eval.text(Parser.value(expression.toString()), at).javaTrim()
                        if (text.isNotEmpty()) fields[name] = text
                    }
                    found.add(Server(id, field(servers, "code", at), field(servers, "name", at), field(servers, "description", at), fields))
                }
            }
            if (found.isEmpty()) found.add(Server(primaryId, "", "", "", emptyMap()))
            val entryVars = entryVars(key, game, emptyMap())
            entryVars["biz"] = gameBiz
            entries.add(Entry(key, gameBiz, primaryId, status(status, element), repository(yml), found, entryVars))
        }
    }

    private fun loadStatics() {
        for (game in entries) {
            if (game.key in statics) continue
            val file = "static_configs/${game.key}.yml"
            if (!config.exists(file)) continue
            val raw = config.read(file)
            val base = LinkedHashMap(raw)
            base.remove("regions")
            Yml.inherit(base, raw)
            val over = Yml.map(raw, "regions")
            val merged = if (over[regionId] == null) base else Yml.merge(base, Yml.asMap(over[regionId]))
            Schema.checkStatics(merged, schema)
            val expanded = Yml.asMap(Parser.deep(merged, game.vars))
            statics[game.key] = expanded
            staticJson[game.key] = Eval.json(expanded)
        }
    }

    fun entryJson(game: Entry): JsonObject {
        val out = JsonObject()
        out.addProperty("id", game.primaryId)
        out.addProperty("key", game.key)
        out.addProperty("biz", game.biz)
        out.addProperty("status", game.status)
        return out
    }

    fun regionJson(): JsonObject {
        val out = JsonObject()
        out.addProperty("id", regionId)
        out.addProperty("name", regionName)
        return out
    }

    fun context(name: String, game: Entry, server: Server?): JsonElement? = when (name) {
        "static" -> staticJson[game.key]
        "entry" -> entryJson(game)
        "server" -> server?.json()
        "region" -> regionJson()
        else -> throw Config.ConfigException("@$name does not exist here (known: @static @entry @server @region, and @this @parent @key inside each:)")
    }

    fun putSource(name: String, id: String, value: JsonElement) {
        sources.getOrPut(name) { LinkedHashMap() }[id] = value
    }

    fun source(name: String): Map<String, JsonElement> = sources[name] ?: throw Config.ConfigException("unknown source '$name' in provider ${id()}")

    fun sourceConfig(name: String): Map<String, Any?> = Yml.map(Yml.map(yml, "sources"), name)

    fun hasSource(name: String) = name in sources

    fun name() = name

    fun regionId() = regionId

    fun regionName() = regionName

    fun id() = "$name/$regionId"

    fun entries(): List<Entry> = entries

    fun api() = api

    fun yml() = yml

    fun schema() = schema

    fun statics(): Map<String, Map<String, Any?>> = statics

    companion object {
        val KEYS = listOf("enabled", "repository", "vars", "http", "auth", "regions", "catalog", "sources")
        val REGION_KEYS = listOf("name", "enabled", "vars", "http", "auth")
        private val SOURCE_KEYS = listOf("enabled", "url", "method", "body", "headers", "content_type", "auth", "expect", "root", "key", "when", "params", "required", "entries", "concurrency", "probe")
        private val PROBE_KEYS = listOf("vary", "from", "walk", "attempts", "wrap", "lines", "patch", "stop_after", "concurrency", "filter")
        private val STATIC_CATALOG_KEYS = listOf("mode", "biz", "entries")
        private val DYNAMIC_CATALOG_KEYS = listOf("mode", "from", "biz", "status", "servers", "entries")
        private val STATIC_ENTRY_KEYS = listOf("enabled", "biz", "status", "repository", "vars", "regions")
        private val DYNAMIC_ENTRY_KEYS = listOf("enabled", "vars")
        private val ENTRY_REGION_KEYS = listOf("enabled", "vars")
        private val STATUS_KEYS = listOf("from", "map", "else")
        private val SERVER_BUILTINS = setOf("each", "id", "code", "name", "description")

        fun regions(file: Config.ProviderFile): Map<String, Any?> {
            val regions = Yml.map(file.yml, "regions")
            if (regions.isEmpty()) return linkedMapOf("global" to mapOf("name" to "Global"))
            for ((id, region) in regions) Yml.allow(Yml.asMap(region), "${file.file} regions.$id", REGION_KEYS)
            return regions
        }

        fun repository(yml: Map<String, Any?>): String = Yml.string(yml, "repository", "games")!!

        fun load(config: Config, file: Config.ProviderFile, regionId: String, api: Api): Provider {
            val yml = file.yml
            Yml.allow(yml, file.file, KEYS)
            val region = Yml.asMap(regions(file)[regionId])
            val provider = Provider(config, file.name, regionId, Yml.string(region, "name", regionId)!!, yml, api)
            for ((key, value) in Yml.map(yml, "vars")) provider.vars[key] = value.toString()
            for ((key, value) in Yml.map(region, "vars")) provider.vars[key] = value.toString()
            provider.vars["region"] = regionId
            provider.vars["region_name"] = provider.regionName
            provider.vars.putAll(Parser.resolve(provider.vars))

            provider.schema = Schema.load(config, "schemas/${file.name}.yml", config.repository(repository(yml)))
            provider.index(false)
            provider.discover()
            provider.loadStatics()
            provider.index(true)
            return provider
        }

        fun candidates(walk: String, version: String, attempts: Int, wrap: Int, lines: Int, patch: Int): List<List<String>> {
            val n = Parser.version(version).numbers()
            if (n == null || n.size < 2) return emptyList()

            val out = ArrayList<String>()
            if (walk == "minor_lines") {
                val groups = ArrayList<List<String>>()
                val minor = n.size - 2
                for (line in 0 until lines) {
                    if (out.size >= attempts) break
                    val group = ArrayList<String>()
                    n[minor]--
                    if (n[minor] < 0) {
                        if (minor == 0) break
                        n[minor] = wrap
                        n[minor - 1]--
                        if (n[minor - 1] < 0) break
                    }
                    var last = if (patch < 0) wrap else patch
                    while (last >= 0 && out.size < attempts) {
                        n[n.size - 1] = last
                        group.add(n.joinToString("."))
                        out.add(n.joinToString("."))
                        last--
                    }
                    if (group.isNotEmpty()) groups.add(group)
                }
                return groups
            }

            for (step in 0 until attempts) {
                var i = n.size - 1
                while (i >= 0 && n[i] == 0) {
                    n[i] = wrap
                    i--
                }
                if (i < 0) break
                n[i]--
                out.add(n.joinToString("."))
            }
            return if (out.isEmpty()) emptyList() else listOf(out)
        }

        private fun root(source: Map<String, Any?>, body: JsonElement): List<JsonElement> {
            val root = Yml.string(source, "root", "")!!.javaTrim()
            return if (root.isEmpty()) listOf(body) else Eval.select(root, body)
        }

        private fun field(servers: Map<String, Any?>, key: String, at: Eval.Element): String {
            val expression = servers[key] ?: return ""
            return Eval.text(Parser.value(expression.toString()), at).javaTrim()
        }

        private fun status(status: Map<String, Any?>, element: Eval.Element): String {
            val fallback = Yml.string(status, "else", "unknown")!!
            if (status.isEmpty()) return "available"
            val raw = Eval.text(Parser.value(Yml.required(status, "from", "catalog status")), element)
            if (raw.isEmpty()) return fallback
            return Yml.map(status, "map")[raw]?.toString() ?: fallback
        }
    }
}
