package app.twintaillauncher.mobius.config

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.ScalarNode
import java.io.IOException
import java.io.Reader
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.Path

class Config private constructor(private val loader: Loader, private val root: MutableMap<String, Any?>) {
    class ProviderFile(@JvmField val name: String, @JvmField val file: String, @JvmField val yml: MutableMap<String, Any?>)

    class ConfigException : RuntimeException {
        constructor(message: String) : super(message)

        constructor(message: String, cause: Throwable) : super(message, cause)
    }

    fun read(relative: String): MutableMap<String, Any?> = loader.read(relative)

    fun exists(relative: String): Boolean = loader.exists(relative)

    fun root(): MutableMap<String, Any?> = root

    fun http(): MutableMap<String, Any?> = Yml.map(root, "http")

    fun providers(): List<ProviderFile> {
        val out = Yml.stringList(root, "providers").map { name ->
            val file = "providers/$name.yml"
            if (!exists(file)) throw ConfigException(Yml.where(root, "providers") + ": provider '$name' has no $file")
            ProviderFile(name, file, read(file))
        }
        if (out.isEmpty()) throw ConfigException("mobius.yml lists no providers")
        return out
    }

    fun repository(id: String): MutableMap<String, Any?> {
        val meta = Yml.map(Yml.map(root, "repositories"), id)
        if (meta.isEmpty()) throw ConfigException("mobius.yml declares no repository '$id'")
        return meta
    }

    private interface Loader {
        fun read(relative: String): MutableMap<String, Any?>

        fun exists(relative: String): Boolean
    }

    private class DirLoader(private val dir: Path) : Loader {
        override fun read(relative: String): MutableMap<String, Any?> {
            val file = dir.resolve(relative)
            if (!Files.isRegularFile(file)) throw ConfigException("config file not found: $file")
            try {
                return Files.newBufferedReader(file).use { parse(relative, it) }
            } catch (e: IOException) {
                throw ConfigException("cannot read $file: ${e.message}", e)
            }
        }

        override fun exists(relative: String) = Files.isRegularFile(dir.resolve(relative))
    }

    private class ResourceLoader : Loader {
        override fun read(relative: String): MutableMap<String, Any?> {
            val path = "$RESOURCE_ROOT/$relative"
            try {
                val stream = Config::class.java.classLoader.getResourceAsStream(path) ?: throw ConfigException("config resource not found: $path")
                return stream.reader().use { parse(relative, it) }
            } catch (e: IOException) {
                throw ConfigException("cannot read $path: ${e.message}", e)
            }
        }

        override fun exists(relative: String) = Config::class.java.classLoader.getResource("$RESOURCE_ROOT/$relative") != null
    }

    private class Tracking(options: LoaderOptions, private val file: String) : SafeConstructor(options) {
        override fun constructMapping2ndStep(node: MappingNode, mapping: MutableMap<Any, Any>) {
            super.constructMapping2ndStep(node, mapping)
            val keys = HashMap<String, Int>()
            for (tuple in node.value) {
                val key = tuple.keyNode
                if (key is ScalarNode) keys.putIfAbsent(key.value, key.startMark.line + 1)
            }
            Yml.remember(mapping, file, node.startMark.line + 1, keys)
        }
    }

    companion object {
        private const val RESOURCE_ROOT = "configs"
        private val ROOT_KEYS = listOf("providers", "http", "repositories")
        private val HTTP_KEYS = listOf("connect_timeout_ms", "request_timeout_ms", "retries", "retry_delay_ms", "user_agent", "headers")
        private val REPOSITORY_KEYS = listOf("message", "append", "output", "group_by", "group", "entry", "order")
        private var override: Path? = null

        @JvmStatic
        fun load(): Config {
            val loader = locate()
            val root = loader.read("mobius.yml")
            Yml.allow(root, "mobius.yml", ROOT_KEYS)
            Yml.allow(Yml.map(root, "http"), "mobius.yml http", HTTP_KEYS)
            for ((id, repo) in Yml.map(root, "repositories")) Yml.allow(Yml.asMap(repo), "repository $id", REPOSITORY_KEYS)
            return Config(loader, root)
        }

        @JvmStatic
        fun from(path: String) {
            val dir = Path.of(path).toAbsolutePath().normalize()
            if (!Files.isDirectory(dir)) throw ConfigException("not a configs directory: $dir")
            if (!Files.isRegularFile(dir.resolve("mobius.yml"))) throw ConfigException("no mobius.yml in $dir")
            override = dir
        }

        @JvmStatic
        fun besideJar(name: String): Path? {
            val code = codeSource() ?: return null
            if (!Files.isRegularFile(code)) return null
            val file = code.parent?.resolve(name) ?: return null
            return if (Files.isRegularFile(file)) file else null
        }

        private fun locate(): Loader {
            override?.let { return DirLoader(it) }
            val code = codeSource()
            if (code != null && Files.isRegularFile(code)) {
                val dir = code.parent?.resolve("configs") ?: Path.of("configs")
                if (!Files.isDirectory(dir)) throw ConfigException("no configs/ next to the jar (expected $dir)")
                return DirLoader(dir.toAbsolutePath().normalize())
            }
            if (Config::class.java.classLoader.getResource("$RESOURCE_ROOT/mobius.yml") == null) {
                throw ConfigException("no configs on the classpath (expected $RESOURCE_ROOT/mobius.yml put your local configs in src/main/resources/$RESOURCE_ROOT)")
            }
            return ResourceLoader()
        }

        private fun codeSource(): Path? = try {
            Config::class.java.protectionDomain.codeSource?.let { Path.of(it.location.toURI()) }
        } catch (e: URISyntaxException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

        @Suppress("UNCHECKED_CAST")
        private fun parse(what: String, reader: Reader): MutableMap<String, Any?> {
            val options = LoaderOptions()
            options.isAllowDuplicateKeys = false
            try {
                val parsed = Yaml(Tracking(options, what)).load<Any?>(reader) ?: return LinkedHashMap()
                if (parsed !is MutableMap<*, *>) throw ConfigException("$what: expected a yaml mapping at the top level")
                return parsed as MutableMap<String, Any?>
            } catch (e: ConfigException) {
                throw e
            } catch (e: RuntimeException) {
                throw ConfigException("cannot parse $what: ${e.message}", e)
            }
        }
    }
}
