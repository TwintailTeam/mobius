package app.twintaillauncher.mobius.tools

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.lang.Parser
import app.twintaillauncher.mobius.manifest.Encoder
import app.twintaillauncher.mobius.manifest.Generator
import app.twintaillauncher.mobius.manifest.Json
import app.twintaillauncher.mobius.manifest.javaBlank
import app.twintaillauncher.mobius.net.Api
import app.twintaillauncher.mobius.net.Loader
import app.twintaillauncher.mobius.net.Provider
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import com.google.protobuf.Message
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale

object Port {
    private const val LANGUAGE = "matching_field matches '[a-z]{2}-[a-z]{2}'"
    private const val LANGUAGE_OR_MINI = "matching_field matches '(mini-)?[a-z]{2}-[a-z]{2}'"
    private val ALL_ROWS = listOf("game_package.full[*]", "game_package.diff[*]", "game_package.variants[*].game_package.full[*]", "game_package.variants[*].game_package.diff[*]", "audio_package[*].package.full[*]", "audio_package[*].package.diff[*]")
    private val DIFF_ROWS = listOf("game_package.diff[*]", "game_package.variants[*].game_package.diff[*]", "audio_package[*].package.diff[*]")

    fun run(bizFilter: List<String>, flags: Map<String, String>): Int {
        val repoFilter = flags["repository"]
        val from = Path.of(flags["from"] ?: ".")
        val outDir = Path.of(flags["out"] ?: "manifests")
        val level = (flags["level"] ?: "19").toInt()
        val pages = (flags["pages"] ?: "3").toInt()

        val all = Loader.load(flags)
        val failed = ArrayList(all.failed)
        var written = 0

        for (loaded in all.loaded) {
            val provider = loaded.provider
            for (game in provider.entries()) {
                if (bizFilter.isNotEmpty() && game.biz !in bizFilter) continue
                if (repoFilter != null && repoFilter != game.repository) continue
                val repoDir = outDir.resolve(game.repository)
                Files.createDirectories(repoDir)
                val descriptor = try {
                    Encoder.descriptorFor(Config.load().repository(game.repository))
                } catch (e: Config.ConfigException) {
                    System.err.println("provider ${provider.id()} skipped: ${e.message}")
                    failed.add(provider.id())
                    continue
                }

                val walked = when (flags["walk"]) {
                    "yostar" -> yostarVersions(provider, game, descriptor, repoDir, level, flags)
                    "json" -> jsonHistory(provider, game, descriptor, repoDir, from, level, flags)
                    "sophon" -> sophonWalk(provider, game, descriptor, repoDir, from, level, flags)
                    else -> null
                }
                if (walked != null) {
                    if (walked) written++ else failed.add(game.biz)
                    continue
                }

                val json = from.resolve(game.biz + ".json")
                if (!Files.isRegularFile(json)) {
                    System.err.println("no old manifest for ${game.biz} at $json")
                    continue
                }

                val old = try {
                    Gson().fromJson(Files.readString(json), JsonObject::class.java)
                } catch (_: RuntimeException) {
                    System.err.println("$json: not a json manifest, skipped")
                    failed.add(game.biz)
                    continue
                }
                if (old == null || !old.has("versions") || !old.get("versions").isJsonArray) {
                    val hint = if (old != null && old.has("game_versions")) " (that file is a game manifest, not a runner one)" else ""
                    System.err.println("$json: no 'versions' array, so nothing to port for ${game.biz}$hint")
                    failed.add(game.biz)
                    continue
                }

                val wanted = Json.select(old, "versions[*].version").map { it.asString }
                if (wanted.isEmpty()) {
                    System.err.println("$json: 'versions' carries no version strings, skipped")
                    failed.add(game.biz)
                    continue
                }

                val history = releases(provider, game, pages, wanted)
                reportGaps(history, game.vars, game.biz)
                provider.putSource("release", game.servers.first().id, history)

                val file = game.file(repoDir)
                val message = ordered(descriptor, Encoder.appendPrevious(Generator(provider).render(game), game.repository, file, flags))
                val compressed = Encoder.compress(message.toByteArray(), level)
                Files.write(file, compressed)
                written++
                System.out.printf("%-18s %2d/%-2d versions ported -> %s (%d bytes)%n", game.biz, history.size(), wanted.size, file, compressed.size)
            }
        }
        Loader.dumpResponses(all, flags)
        if (written == 0) System.err.println("nothing ported")
        return Loader.report(Loader.Loadout(all.loaded, failed, all.skipped), if (written == 0) 1 else 0)
    }

    private fun sophonWalk(provider: Provider, game: Provider.Entry, descriptor: Descriptors.Descriptor, repoDir: Path, from: Path, level: Int, flags: Map<String, String>): Boolean {
        val endpoint = provider.sourceConfig("build_main")
        if (endpoint.isEmpty()) {
            System.err.println("${game.biz}: provider ${provider.id()} has no build_main source, skipped")
            return false
        }
        val branches = provider.source("branch")

        val byTag = LinkedHashMap<String, MutableMap<String, JsonObject>>()
        var currentTag = ""
        for (region in game.servers) {
            val m = Json.obj(branches[region.id], "main") ?: continue
            val tag = Json.text(m, "tag")
            if (tag.isEmpty()) continue
            if (currentTag.isEmpty()) currentTag = tag

            val tags = ArrayList<String>()
            tags.add(tag)
            for (line in Provider.candidates("minor_lines", tag, 40, 9, 30, 0)) tags.addAll(line)

            val fixed = linkedMapOf(
                "branch" to Json.text(m, "branch"),
                "package_id" to Json.text(m, "package_id"),
                "password" to Json.text(m, "password"),
                "plat_app" to region.id,
            )

            for (candidate in tags) {
                val params = LinkedHashMap(fixed)
                params["tag"] = candidate
                val body = try {
                    provider.api().fetch("walk_${region.id}_$candidate", "sophon_build", endpoint, game.vars, params)
                } catch (_: RuntimeException) {
                    continue
                }
                val data = Json.obj(body, "data")
                if (data == null || !Eval.test("retcode == 0", Eval.Element(body))) continue
                byTag.getOrPut(candidate) { LinkedHashMap() }[region.code] = data
            }
        }
        if (byTag.isEmpty()) {
            System.err.println("${game.biz}: sophon answered for no tag, nothing walked")
            return false
        }

        val oldByVersion = Dumps.sophonEraHistory(from.resolve(game.biz + ".json"), game.biz)
        val assumeScenario = flags["assume-scenario"] ?: ""
        val scenarioFrom = flags["scenario-from"] ?: ""

        var message = Generator(provider).render(game)
        val manifestField = descriptor.findFieldByName("game_manifest")
        if (manifestField == null || !message.hasField(manifestField)) {
            System.err.println("${game.biz}: rendered manifest has no game_manifest, nothing walked")
            return false
        }
        val current = message.getField(manifestField) as DynamicMessage
        val listField = current.descriptorForType.findFieldByName("version_list")
        val manifestBuilder = current.toBuilder()
        var walked = 0
        var backfilled = 0
        val single = game.servers.size == 1
        for ((tag, perRegion) in byTag) {
            if (tag == currentTag) continue
            val old = oldByVersion[tag]
            val version = sophonVersion(tag, perRegion, old, single)
            if (assumeScenario.isNotEmpty() && Parser.version(tag).atLeast(Parser.version(scenarioFrom))) stampScenario(version, assumeScenario)
            val password = Dumps.oldArchivePassword(old)
            if (password.isNotEmpty()) stampPassword(version, password)
            Dumps.oldAssets(old)?.let { version.add("asset_info", it) }
            manifestBuilder.addRepeatedField(listField, Json.message(listField.messageType, version))
            if (diffCount(version) > 0) backfilled++
            walked++
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build()
        val file = game.file(repoDir)
        message = ordered(descriptor, Encoder.appendPrevious(message, game.repository, file, flags))
        val compressed = Encoder.compress(message.toByteArray(), level)
        Files.write(file, compressed)
        System.out.printf("%-18s %2d walked + 1 current, %d with diffs ported -> %s (%d bytes)%n", game.biz, walked, backfilled, file, compressed.size)
        return true
    }

    private fun sophonVersion(tag: String, perRegion: Map<String, JsonObject>, old: JsonObject?, single: Boolean): JsonObject {
        val version = JsonObject()
        version.addProperty("version", tag)
        if (single) {
            val pkg = JsonObject()
            val full = JsonArray()
            for (data in perRegion.values) full.addAll(sophonRows(data, false))
            if (!full.isEmpty) pkg.add("full", full)
            if (Dumps.sophonEra(old)) {
                val diff = Dumps.oldDiffs(Json.obj(old, "game"))
                if (!diff.isEmpty) pkg.add("diff", diff)
            }
            if (!pkg.isEmpty) version.add("game_package", pkg)
            val audio = sophonAudio(perRegion.values.firstOrNull(), old)
            if (!audio.isEmpty) version.add("audio_package", audio)
            return version
        }
        val variants = JsonArray()
        for ((key, data) in perRegion) {
            val full = sophonRows(data, false)
            if (full.isEmpty) continue
            val pkg = JsonObject()
            pkg.add("full", full)
            val variant = JsonObject()
            variant.addProperty("key", key)
            variant.add("game_package", pkg)
            variants.add(variant)
        }
        if (!variants.isEmpty) {
            val pkg = JsonObject()
            pkg.add("variants", variants)
            version.add("game_package", pkg)
        }
        return version
    }

    private fun sophonRows(data: JsonObject?, audio: Boolean): JsonArray {
        val out = JsonArray()
        for (e in Json.select(data, "manifests[*]")) {
            if (!e.isJsonObject) continue
            val m = e.asJsonObject
            val scope = Eval.Element(m)
            if (if (audio) !Eval.test(LANGUAGE, scope) else Eval.test(LANGUAGE_OR_MINI, scope)) continue
            val md = Json.obj(m, "manifest") ?: continue
            val down = Json.obj(m, "manifest_download") ?: continue
            val sizes = Json.obj(m, "deduplicated_stats") ?: Json.obj(m, "stats")
            val row = JsonObject()
            row.addProperty("file_url", Json.text(down, "url_prefix") + "/" + Json.text(md, "id"))
            row.addProperty("file_hash", "md5:" + Json.text(md, "checksum"))
            row.addProperty("compressed_size", if (sizes == null) "0" else Json.text(sizes, "compressed_size"))
            row.addProperty("decompressed_size", if (sizes == null) "0" else Json.text(sizes, "uncompressed_size"))
            if (Json.obj(m, "chunk_download") != null) row.addProperty("resource_base_url", Json.text(m, "chunk_download.url_prefix"))
            if (audio) row.addProperty("language", Json.text(m, "matching_field"))
            out.add(row)
        }
        return out
    }

    private fun sophonAudio(data: JsonObject?, old: JsonObject?): JsonArray {
        val out = JsonArray()
        val rows = sophonRows(data, true)
        val diffs = LinkedHashMap<String, JsonArray>()
        if (Dumps.sophonEra(old) && Json.obj(old, "audio") != null) {
            for (e in Dumps.oldDiffs(Json.obj(old, "audio"))) {
                if (!e.isJsonObject) continue
                val row = e.asJsonObject
                val lang = Json.text(row, "language")
                row.remove("language")
                diffs.getOrPut(lang) { JsonArray() }.add(row)
            }
        }
        for (e in rows) {
            val row = e.asJsonObject
            val lang = Json.text(row, "language")
            row.remove("language")
            val pkg = JsonObject()
            val full = JsonArray()
            full.add(row)
            pkg.add("full", full)
            val diff = diffs[lang]
            if (diff != null && !diff.isEmpty) pkg.add("diff", diff)
            val track = JsonObject()
            track.addProperty("language", lang)
            track.add("package", pkg)
            out.add(track)
        }
        return out
    }

    private fun jsonHistory(provider: Provider, game: Provider.Entry, descriptor: Descriptors.Descriptor, repoDir: Path, from: Path, level: Int, flags: Map<String, String>): Boolean {
        val name = flags["from-name"] ?: game.biz
        val oldByVersion = Dumps.sophonEraHistory(from.resolve("$name.json"), game.biz)
        if (oldByVersion.isEmpty()) {
            System.err.println("${game.biz}: no old history at ${from.resolve("$name.json")}, nothing ported")
            return false
        }

        var message = Generator(provider).render(game)
        val manifestField = descriptor.findFieldByName("game_manifest")
        if (manifestField == null || !message.hasField(manifestField)) {
            System.err.println("${game.biz}: rendered manifest has no game_manifest, nothing ported")
            return false
        }
        val current = message.getField(manifestField) as DynamicMessage
        val listField = current.descriptorForType.findFieldByName("version_list")
        val currentVersion = Json.text(Json.of(current), "latest_version")
        val manifestBuilder = current.toBuilder()

        var ported = 0
        var withDiffs = 0
        for ((key, old) in oldByVersion) {
            if (key.isEmpty() || key == currentVersion) continue
            val version = jsonVersion(key, old) ?: continue
            flags["hash-index"]?.let { fillIndexHashes(version, provider, game, key, it) }
            manifestBuilder.addRepeatedField(listField, Json.message(listField.messageType, version))
            if (diffCount(version) > 0) withDiffs++
            ported++
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build()

        val file = game.file(repoDir)
        message = ordered(descriptor, Encoder.appendPrevious(message, game.repository, file, flags))
        if ("assume-sequence" in flags) message = sequenced(descriptor, message)
        val compressed = Encoder.compress(message.toByteArray(), level)
        Files.write(file, compressed)
        System.out.printf("%-18s %2d ported + 1 current, %d with diffs -> %s (%d bytes)%n", game.biz, ported, withDiffs, file, compressed.size)
        return true
    }

    private fun jsonVersion(version: String, old: JsonObject): JsonObject? {
        val out = JsonObject()
        out.addProperty("version", version)
        val pkg = JsonObject()
        val full = Dumps.oldFulls(Json.obj(old, "game"))
        if (!full.isEmpty) pkg.add("full", full)
        val diff = Dumps.oldDiffs(Json.obj(old, "game"))
        if (!diff.isEmpty) pkg.add("diff", diff)
        if (!pkg.isEmpty) out.add("game_package", pkg)

        val tracks = JsonArray()
        val audio = Json.obj(old, "audio")
        if (audio != null) {
            val byLanguage = LinkedHashMap<String, JsonObject>()
            for (arm in listOf("full", "diff")) {
                val rows = if (arm == "full") Dumps.oldFulls(audio) else Dumps.oldDiffs(audio)
                for (e in rows) {
                    val row = e.asJsonObject
                    val language = Json.text(row, "language")
                    row.remove("language")
                    val pack = byLanguage.getOrPut(language) { JsonObject() }
                    if (!pack.has(arm)) pack.add(arm, JsonArray())
                    pack.getAsJsonArray(arm).add(row)
                }
            }
            for ((language, pack) in byLanguage) {
                val track = JsonObject()
                track.addProperty("language", language)
                track.add("package", pack)
                tracks.add(track)
            }
        }
        if (!tracks.isEmpty) out.add("audio_package", tracks)

        val base = Dumps.oldResourceBase(old)
        if (base.isNotEmpty()) stampBase(out, base)
        val password = Dumps.oldArchivePassword(old)
        if (password.isNotEmpty()) stampPassword(out, password)
        Dumps.oldAssets(old)?.let { out.add("asset_info", it) }
        return if (out.size() > 1) out else null
    }

    private fun yostarVersions(provider: Provider, game: Provider.Entry, descriptor: Descriptors.Descriptor, repoDir: Path, level: Int, flags: Map<String, String>): Boolean {
        val wanted = flags["versions"] ?: ""
        if (wanted.javaBlank()) {
            System.err.println("${game.biz}: --walk yostar needs --versions")
            return false
        }
        val config = provider.sourceConfig("file_list")
        val index = provider.sourceConfig("zip_index")
        if (config.isEmpty() || index.isEmpty()) {
            System.err.println("${game.biz}: provider ${provider.id()} has no file_list and zip_index sources")
            return false
        }
        val region = game.servers.first().id
        val source = provider.source("game")[region]
        val cdns = provider.source("cdn")[region]
        if (source == null || !source.isJsonObject) {
            System.err.println("${game.biz}: no game source to derive a file path from")
            return false
        }
        val latest = Json.text(source, "game_latest_version")
        val path = Json.text(source, "game_latest_file_path")
        val cdn = Json.text(cdns, "primary_cdn")

        var message = Generator(provider).render(game)
        val manifestField = descriptor.findFieldByName("game_manifest")
        val current = message.getField(manifestField) as DynamicMessage
        val listField = current.descriptorForType.findFieldByName("version_list")
        val manifestBuilder = current.toBuilder()

        var added = 0
        for (version in Parser.list(wanted)) {
            if (version == latest) continue
            val candidate = path.replace(latest, version)
            val answer = try {
                provider.api().fetch("yostar_${game.biz}_$version", "config_json", config, game.vars, mapOf("version" to version, "file_path" to candidate))
            } catch (e: RuntimeException) {
                System.err.println("${game.biz} $version: config lookup failed: ${e.message}")
                continue
            }
            val url = Json.text(answer, "data.url")
            if (url.isEmpty()) {
                System.err.println("${game.biz} $version: the api serves no index for it, skipped")
                continue
            }
            val listing = try {
                provider.api().fetch("yostar_index_${game.biz}_$version", "zip_index", index, game.vars, mapOf("index_url" to url))
            } catch (e: RuntimeException) {
                System.err.println("${game.biz} $version: index unavailable: ${e.message}")
                continue
            }
            var total = 0L
            for (size in Json.select(listing, "file[*].size")) {
                if (size.isJsonPrimitive && size.asString.isNotEmpty()) total += size.asString.toLong()
            }
            val row = JsonObject()
            row.addProperty("file_url", url)
            row.addProperty("compressed_size", total.toString())
            row.addProperty("decompressed_size", total.toString())
            val base = Json.text(listing, "source")
            if (cdn.isNotEmpty() && base.isNotEmpty()) row.addProperty("resource_base_url", cdn + base)
            val full = JsonArray()
            full.add(row)
            val pkg = JsonObject()
            pkg.add("full", full)
            val entry = JsonObject()
            entry.addProperty("version", version)
            entry.add("game_package", pkg)
            manifestBuilder.addRepeatedField(listField, Json.message(listField.messageType, entry))
            added++
        }
        if (added == 0) {
            System.err.println("${game.biz}: no version added")
            return false
        }
        message = message.toBuilder().setField(manifestField, manifestBuilder.build()).build()
        val file = game.file(repoDir)
        message = ordered(descriptor, Encoder.appendPrevious(message, game.repository, file, flags))
        val compressed = Encoder.compress(message.toByteArray(), level)
        Files.write(file, compressed)
        System.out.printf("%-18s %2d pulled + 1 current -> %s (%d bytes)%n", game.biz, added, file, compressed.size)
        return true
    }

    private fun ordered(descriptor: Descriptors.Descriptor, message: DynamicMessage): DynamicMessage {
        val manifestField = descriptor.findFieldByName("game_manifest")
        if (manifestField == null || !message.hasField(manifestField)) return message
        val game = message.getField(manifestField) as DynamicMessage
        val listField = game.descriptorForType.findFieldByName("version_list")
        if (listField == null || game.getRepeatedFieldCount(listField) < 2) return message
        val versionField = listField.messageType.findFieldByName("version")

        val entries = (0 until game.getRepeatedFieldCount(listField)).map { game.getRepeatedField(listField, it) }
            .sortedWith { left, right -> Parser.version((right as Message).getField(versionField).toString()).compareTo(Parser.version((left as Message).getField(versionField).toString())) }

        val builder = game.toBuilder().clearField(listField)
        for (entry in entries) builder.addRepeatedField(listField, entry)
        return message.toBuilder().setField(manifestField, builder.build()).build()
    }

    private fun sequenced(descriptor: Descriptors.Descriptor, message: DynamicMessage): DynamicMessage {
        val manifestField = descriptor.findFieldByName("game_manifest")
        if (manifestField == null || !message.hasField(manifestField)) return message
        val manifest = message.getField(manifestField) as DynamicMessage
        val listField = manifest.descriptorForType.findFieldByName("version_list")
        if (listField == null || manifest.getRepeatedFieldCount(listField) < 2) return message
        val sequenceField = listField.messageType.findFieldByName("build_sequence") ?: return message

        val first = manifest.getRepeatedField(listField, 0) as DynamicMessage
        val latest = try {
            (first.getField(sequenceField) as String).toLong()
        } catch (_: NumberFormatException) {
            System.err.println("--assume-sequence: the current entry reports no build sequence, left alone")
            return message
        }
        val manifestBuilder = manifest.toBuilder()
        for (i in 1 until manifestBuilder.getRepeatedFieldCount(listField)) {
            val entry = manifestBuilder.getRepeatedField(listField, i) as DynamicMessage
            if ((entry.getField(sequenceField) as String).isNotEmpty()) continue
            val sequence = latest - i
            if (sequence < 1) break
            manifestBuilder.setRepeatedField(listField, i, entry.toBuilder().setField(sequenceField, sequence.toString()).build())
        }
        return message.toBuilder().setField(manifestField, manifestBuilder.build()).build()
    }

    private fun stampScenario(version: JsonObject, scenario: String) {
        for (rows in ALL_ROWS) {
            for (row in Json.select(version, rows)) {
                val list = JsonArray()
                list.add(scenario)
                row.asJsonObject.add("scenarios", list)
            }
        }
    }

    private fun stampBase(version: JsonObject, base: String) {
        for (rows in listOf("game_package.full[*]", "game_package.diff[*]")) {
            for (row in Json.select(version, rows)) {
                if (Json.text(row, "resource_base_url").isEmpty()) row.asJsonObject.addProperty("resource_base_url", base)
            }
        }
    }

    private fun stampPassword(version: JsonObject, password: String) {
        for (row in Json.select(version, "game_package.diff[*]")) row.asJsonObject.addProperty("archive_password", password)
    }

    private fun diffCount(version: JsonObject): Int = DIFF_ROWS.sumOf { Json.select(version, it).size }

    private fun releases(provider: Provider, game: Provider.Entry, pages: Int, wanted: List<String>): JsonArray {
        val vars = game.vars
        val repos = listOf(vars["repo"] ?: "") + Parser.list(vars["legacy_repos"] ?: "")
        val outstanding = wanted.mapTo(ArrayList()) { it.lowercase(Locale.getDefault()) }

        val byVersion = LinkedHashMap<String, JsonElement>()
        for (repo in repos) {
            if (repo.isEmpty() || outstanding.isEmpty()) continue
            for (page in 1..pages) {
                val endpoint = mapOf("url" to (vars["api"] ?: "https://api.github.com") + "/repos/" + repo + "/releases?per_page=100&page=" + page)
                val body = try {
                    provider.api().fetchElement(repo.replace('/', '_') + "_p" + page, "releases", endpoint, vars, emptyMap())
                } catch (e: Api.ApiException) {
                    System.err.println("warn: $repo page $page: ${e.message}")
                    break
                }
                if (!body.isJsonArray || body.asJsonArray.isEmpty) break
                for (release in body.asJsonArray) {
                    val version = versionOf(release, vars)
                    if (version.isEmpty()) continue
                    val key = version.lowercase(Locale.getDefault())
                    if (byVersion.putIfAbsent(key, release) == null) outstanding.remove(key)
                }
                if (outstanding.isEmpty()) break
            }
        }

        val out = JsonArray()
        for (want in wanted) {
            val release = byVersion[want.lowercase(Locale.getDefault())]
            if (release == null) {
                System.err.println("warn: ${game.biz} $want: no release upstream, skipped")
                continue
            }
            out.add(release)
        }
        return out
    }

    private fun reportGaps(releases: JsonArray, vars: Map<String, String>, biz: String) {
        for (arch in listOf("x86_64", "aarch64")) {
            val assetNeedle = vars[arch + "_asset"] ?: ""
            val validationNeedle = vars[arch + "_validation"] ?: ""
            if (assetNeedle.isEmpty()) continue

            for (release in releases) {
                val version = versionOf(release, vars)
                val archive = Eval.first("assets[name~=$assetNeedle]", release) ?: continue
                val validation = if (validationNeedle.isEmpty()) null else Eval.first("assets[name~=$validationNeedle]", release)
                val gaps = ArrayList<String>()
                if (hasDigest(archive)) gaps.add("archive_hash")
                if (validation == null) gaps.add("validation_file_url") else if (hasDigest(validation)) gaps.add("validation_file_hash")
                if (gaps.isNotEmpty()) System.err.println("gap: $biz $version $arch: ${gaps.joinToString(", ")}")
            }
        }
    }

    private fun hasDigest(asset: JsonElement): Boolean = Json.text(asset, "digest").isEmpty()

    private fun versionOf(release: JsonElement, vars: Map<String, String>): String {
        val needle = vars["x86_64_asset"] ?: ""
        if (needle.isEmpty() || !release.isJsonObject) return ""
        val asset = Eval.first("assets[name~=$needle]", release)
        if (asset == null || !asset.isJsonObject) return ""
        return Generator.extract(vars["version_pattern"] ?: ".*", vars["version_template"] ?: "\$0", Json.text(asset, "name"))
    }

    private fun fillIndexHashes(version: JsonObject, provider: Provider, game: Provider.Entry, tag: String, dir: String) {
        val agent = Yml.string(Yml.map(provider.yml(), "http"), "user_agent", "mobius/1.0")!!
        for (arm in listOf("full", "diff")) {
            var index = 0
            for (element in Json.select(version, "game_package.$arm[*]")) {
                val row = element.asJsonObject
                index++
                if (Json.text(row, "file_hash").isNotEmpty() || Json.text(row, "file_url").isEmpty()) continue
                val md5 = md5Of(Json.text(row, "file_url"), agent, Path.of(dir).resolve("${game.biz}-$tag-$arm$index.json"))
                if (md5.isEmpty()) continue
                row.addProperty("file_hash", "md5:$md5")
                println("  hashed $tag $arm $md5")
            }
        }
    }

    private fun md5Of(url: String, agent: String, save: Path): String = try {
        Files.createDirectories(save.parent)
        val request = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", agent).timeout(Duration.ofMinutes(5)).build()
        val response = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build().send(request, HttpResponse.BodyHandlers.ofFile(save))
        if (response.statusCode() / 100 != 2) {
            System.err.println("$url: http ${response.statusCode()}, hash left empty")
            ""
        } else {
            val digest = MessageDigest.getInstance("MD5")
            Files.newInputStream(save).use { stream ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    } catch (e: Exception) {
        System.err.println("$url: ${e.message}, hash left empty")
        ""
    }
}
