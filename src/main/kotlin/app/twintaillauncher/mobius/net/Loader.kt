package app.twintaillauncher.mobius.net

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

object Loader {
    @JvmRecord
    data class Loaded(val provider: Provider, val statics: Map<String, Map<String, Any?>>)

    @JvmRecord
    data class Loadout(val loaded: List<Loaded>, val failed: List<String>, val skipped: List<String>)

    private class Planned(val id: String, val file: Config.ProviderFile, val region: String, val offline: Path?)

    fun load(flags: Map<String, String>): Loadout {
        val config = Config.load()
        val offlineDir = flags["offline"]?.let { Path.of(it) }
        val only = flags["provider"]
        val repoFilter = flags["repository"]
        val save = flags["save-responses"]

        val planned = ArrayList<Planned>()
        val skipped = ArrayList<String>()
        var matched = false

        for (file in config.providers()) {
            val yml = file.yml
            Yml.allow(yml, file.file, Provider.KEYS)
            if (repoFilter != null && !declaresRepository(yml, repoFilter)) continue
            val providerOn = Yml.bool(yml, "enabled", true)

            for ((region, settings) in Provider.regions(file)) {
                val id = file.name + "/" + region
                if (only != null && only != id && only != file.name) continue
                matched = true
                if (!providerOn || !Yml.bool(Yml.asMap(settings), "enabled", true)) {
                    System.err.println("provider $id disabled, skipped")
                    skipped.add(id)
                    continue
                }
                planned.add(Planned(id, file, region, offlineDir?.resolve(region)))
            }
        }

        val results = arrayOfNulls<Loaded>(planned.size)
        val stragglers = ArrayList<Int>()
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val futures = planned.map { p -> pool.submit<Loaded> { loadOne(config, p, save) } }
            for ((i, future) in futures.withIndex()) {
                try {
                    results[i] = future.get()
                } catch (e: ExecutionException) {
                    System.err.println("provider ${planned[i].id} failed: ${e.cause!!.message}")
                    stragglers.add(i)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }

        val failed = ArrayList<String>()
        for (i in stragglers) {
            try {
                results[i] = loadOne(config, planned[i], save)
                System.err.println("provider ${planned[i].id} recovered on retry")
            } catch (e: RuntimeException) {
                System.err.println("provider ${planned[i].id} failed on retry: ${e.message}")
                failed.add(planned[i].id)
            }
        }

        if (!matched) {
            throw Config.ConfigException("no provider matched" + (if (only == null) "" else " --provider $only") + if (repoFilter == null) "" else " --repository $repoFilter")
        }
        return Loadout(results.filterNotNull(), failed, skipped)
    }

    fun report(all: Loadout, code: Int): Int {
        if (all.failed.isEmpty()) return code
        System.err.println("failed providers: " + all.failed.joinToString(", "))
        return 1
    }

    fun dumpResponses(all: Loadout, flags: Map<String, String>) {
        val save = flags["save-responses"] ?: return
        for (loaded in all.loaded) loaded.provider.api().dumpTo(Path.of(save).resolve(loaded.provider.regionId()))
    }

    private fun loadOne(config: Config, planned: Planned, save: String?): Loaded {
        val yml = planned.file.yml
        val region = Yml.asMap(Provider.regions(planned.file)[planned.region])
        val http = Api.mergeHttp(Api.mergeHttp(config.http(), Yml.map(yml, "http")), Yml.map(region, "http"))
        val auth = Yml.map(region, "auth").ifEmpty { Yml.map(yml, "auth") }

        val api = Api(http, auth, planned.offline)
        val provider = Provider.load(config, planned.file, planned.region, api)
        if (save != null) api.dumpTo(Path.of(save).resolve(planned.region))
        return Loaded(provider, provider.statics())
    }

    private fun declaresRepository(yml: Map<String, Any?>, repository: String): Boolean {
        val providerLevel = Provider.repository(yml)
        if (providerLevel == repository) return true
        return Yml.map(Yml.map(yml, "catalog"), "entries").values.any {
            it is Map<*, *> && Yml.string(Yml.asMap(it), "repository", providerLevel) == repository
        }
    }
}
