package app.twintaillauncher.mobius

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.lang.Parser
import app.twintaillauncher.mobius.net.Api
import app.twintaillauncher.mobius.tools.Port
import java.io.IOException
import java.security.Security
import kotlin.system.exitProcess

object Main {
    private val HELP = """
        Usage: java -jar mobius.jar <command> [biz...] [options]

        Commands:
          games                     List games and runners
          extract [biz...]          Print manifests as JSON
          encode [biz...]           Write manifests and repository.json
          decode [biz...]           Print .ttm files as JSON
          port [biz...]             Import old versions
          help                      Show help

        Options:
          --configs <dir>           Config directory (default: ./configs)
          --provider <name>         Provider or provider/region
          --repository <id>         Repository
          --out <dir>               Manifest directory (default: manifests)
          --level <n>               Zstd level (default: 19)
          --fresh                   Replace instead of append
          --compact                 Compact JSON
          --save-responses <dir>    Save API responses
          --offline <dir>           Use saved API responses
          --help                    Show help

        Decode:
          --json-out <dir>          Write JSON files
          --message <name>          Proto message (default: TwintailManifest)

        Port:
          --from <dir>              Old JSON manifests
          --from-name <name>        JSON file name (default: <biz>)
          --pages <n>               Release pages (default: 3)
          --walk sophon             Walk sophon tags
          --walk json               Walk --from versions
          --walk yostar             Walk --versions
          --versions <a,b,c>        Versions for --walk yostar
          --assume-scenario <id>    Scenario for walked versions
          --scenario-from <v>       Minimum version for --assume-scenario
          --assume-sequence         Infer build_sequence
          --hash-index <dir>        Hash index files into <dir>
        """.trimIndent()

    @JvmStatic
    fun main(args: Array<String>) {
        Security.setProperty("networkaddress.cache.ttl", "0")
        exitProcess(run(args))
    }

    private fun run(args: Array<String>): Int = try {
        val parsed = Parser.arguments(HELP, args)
        val flags = parsed.flags
        val positional = parsed.positional
        val command = if (positional.isEmpty() || "help" in flags) "help" else positional.first()
        val rest = positional.drop(1)
        flags["configs"]?.let { Config.from(it) }
        when (command) {
            "games" -> Commands.games(flags)
            "extract" -> Commands.extract(rest, flags)
            "encode" -> Commands.encode(rest, flags)
            "decode" -> Commands.decode(rest, flags)
            "port" -> Port.run(rest, flags)
            "help", "-h" -> {
                println(HELP)
                0
            }
            else -> {
                System.err.println("unknown command: $command")
                println(HELP)
                2
            }
        }
    } catch (e: Config.ConfigException) {
        System.err.println("error: ${e.message}")
        1
    } catch (e: Api.ApiException) {
        System.err.println("error: ${e.message}")
        1
    } catch (e: IOException) {
        System.err.println("io error: ${e.message}")
        1
    }
}
