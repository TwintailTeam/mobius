package app.twintaillauncher.mobius

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.manifest.Encoder
import app.twintaillauncher.mobius.manifest.Generator
import app.twintaillauncher.mobius.manifest.Json
import app.twintaillauncher.mobius.manifest.Repository
import app.twintaillauncher.mobius.net.Loader
import app.twintaillauncher.mobius.net.Provider
import com.google.gson.GsonBuilder
import com.google.protobuf.DynamicMessage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object Commands {
    private const val DISPLAY_NAME = "game_manifest.display_name | runner_manifest.display_name"

    @JvmStatic
    fun games(flags: Map<String, String>): Int {
        val all = Loader.load(flags)
        for (loaded in all.loaded) {
            println("provider: " + loaded.provider.id())
            for (entry in loaded.provider.entries()) {
                System.out.printf("  %-14s %-12s %-22s servers=%d%n", entry.biz, entry.status, entry.primaryId, entry.servers.size)
                for (server in entry.servers) {
                    if (entry.servers.size == 1 && server.code.isEmpty()) continue
                    System.out.printf("      %-20s %-22s %s%n", server.code, server.id, server.description)
                }
            }
        }
        return Loader.report(all, 0)
    }

    @JvmStatic
    fun extract(bizFilter: List<String>, flags: Map<String, String>): Int {
        val builder = GsonBuilder().serializeNulls()
        if ("compact" !in flags) builder.setPrettyPrinting()
        val gson = builder.create()
        val all = Loader.load(flags)
        try {
            for (loaded in all.loaded) {
                for (entry in loaded.provider.entries()) {
                    if (bizFilter.isNotEmpty() && entry.biz !in bizFilter) continue
                    println(gson.toJson(Json.of(Generator(loaded.provider).render(entry))))
                }
            }
        } finally {
            Loader.dumpResponses(all, flags)
        }
        return Loader.report(all, 0)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun encode(bizFilter: List<String>, flags: Map<String, String>): Int {
        val repoFilter = flags["repository"]
        val outDir = Path.of(flags["out"] ?: "manifests")
        val level = (flags["level"] ?: "19").toInt()
        Files.createDirectories(outDir)

        var written = 0
        var raw = 0L
        var packed = 0L
        val index = LinkedHashMap<String, MutableList<Map<String, Any>>>()
        val all = Loader.load(flags)
        for (loaded in all.loaded) {
            val provider = loaded.provider
            for (entry in provider.entries()) {
                if (bizFilter.isNotEmpty() && entry.biz !in bizFilter) continue
                val repository = entry.repository
                if (repoFilter != null && repoFilter != repository) continue
                val repoDir = Files.createDirectories(outDir.resolve(repository))
                val file = entry.file(repoDir)

                val rendered = Generator(provider).render(entry)
                val serialized = Encoder.appendPrevious(rendered, repository, file, flags).toByteArray()
                val compressed = Encoder.compress(serialized, level)
                Files.write(file, compressed)

                val row = linkedMapOf<String, Any>(
                    "id" to entry.biz,
                    "name" to displayName(rendered, entry, loaded.statics[entry.key]),
                    "game_key" to entry.key,
                    "region" to provider.regionId(),
                    "region_name" to provider.regionName(),
                    "publisher" to provider.name(),
                    "manifest" to file.fileName.toString(),
                    "size" to compressed.size,
                )
                val servers = entry.servers.filter { it.code.isNotEmpty() }.map {
                    linkedMapOf("display_name" to it.description.ifEmpty { it.name }, "id" to it.code)
                }
                if (servers.isNotEmpty()) row["servers"] = servers
                index.getOrPut(repository) { ArrayList() }.add(row)

                raw += serialized.size
                packed += compressed.size
                written++
                System.out.printf("%-19s %9d -> %8d bytes  %s%n", entry.biz, serialized.size, compressed.size, file)
            }
        }
        if (written == 0) {
            System.err.println("nothing matched" + if (bizFilter.isEmpty()) "" else ": $bizFilter")
            return 1
        }
        System.out.printf("%d manifests, %d -> %d bytes (%.1f%% of protobuf)%n", written, raw, packed, 100.0 * packed / raw)
        val merge = bizFilter.isNotEmpty() || all.failed.isNotEmpty() || all.skipped.isNotEmpty() || "provider" in flags
        for ((repository, rows) in index) Repository.write(Config.load(), repository, outDir.resolve(repository), rows, merge)
        return Loader.report(all, 0)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun decode(bizFilter: List<String>, flags: Map<String, String>): Int {
        val outDir = Path.of(flags["out"] ?: "manifests")
        val repoFilter = flags["repository"]
        val jsonOut = flags["json-out"]
        val descriptor = Encoder.descriptorFor(flags["message"] ?: "TwintailManifest")
        if (!Files.isDirectory(outDir)) throw Config.ConfigException("$outDir is not a directory")

        val files = ArrayList<Path>()
        for (repo in sortedList(outDir)) {
            if (!Files.isDirectory(repo)) continue
            if (repoFilter != null && repo.fileName.toString() != repoFilter) continue
            for (file in sortedList(repo)) {
                val name = file.fileName.toString()
                if (!name.endsWith(".ttm")) continue
                if (bizFilter.isNotEmpty() && name.removeSuffix(".ttm") !in bizFilter) continue
                files.add(file)
            }
        }
        if (files.isEmpty()) {
            System.err.println("no .ttm files matched")
            return 1
        }

        val pretty = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
        for (file in files) {
            val text = pretty.toJson(Json.of(Encoder.decode(descriptor, Files.readAllBytes(file))))
            if (jsonOut == null) {
                println("=== $file")
                println(text)
            } else {
                val target = Path.of(jsonOut).resolve(outDir.relativize(file).toString().removeSuffix(".ttm") + ".json")
                Files.createDirectories(target.parent)
                Files.writeString(target, text + System.lineSeparator())
                System.out.printf("%-42s -> %s%n", file, target)
            }
        }
        return 0
    }

    private fun sortedList(dir: Path): List<Path> = Files.list(dir).use { it.sorted().toList() }

    private fun displayName(rendered: DynamicMessage, entry: Provider.Entry, statics: Map<String, Any?>?): String {
        val declared = if (statics == null) "" else Yml.string(statics, "display_name", "")!!
        if (declared.isNotEmpty()) return declared
        val name = Eval.first(DISPLAY_NAME, Json.of(rendered))
        if (name != null && name.isJsonPrimitive && name.asString.isNotEmpty()) return name.asString
        return entry.servers.first().name.ifEmpty { entry.biz }
    }
}
