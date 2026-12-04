package app.twintaillauncher.mobius.config

import java.util.Collections
import java.util.IdentityHashMap

object Yml {
    private class Origin(val where: String, val keys: MutableMap<String, String>)

    private val ORIGINS: MutableMap<Any?, Origin> = Collections.synchronizedMap(IdentityHashMap())

    @JvmStatic
    fun remember(map: Any?, file: String, line: Int, keys: Map<String, Int>) {
        val places = HashMap<String, String>()
        for ((key, at) in keys) places[key] = "$file:$at"
        ORIGINS.putIfAbsent(map, Origin("$file:$line", places))
    }

    @JvmStatic
    fun inherit(copy: Any?, original: Any?) {
        val from = ORIGINS[original] ?: return
        val had = ORIGINS[copy]
        if (had == null) ORIGINS[copy] = Origin(from.where, HashMap(from.keys)) else had.keys.putAll(from.keys)
    }

    @JvmStatic
    fun where(map: Any?): String = ORIGINS[map]?.where ?: "?"

    @JvmStatic
    fun where(map: Any?, key: String): String {
        val origin = ORIGINS[map] ?: return "?"
        return origin.keys[key] ?: origin.where
    }

    @JvmStatic
    fun map(node: Map<String, Any?>, key: String): MutableMap<String, Any?> {
        val v = node[key] ?: return LinkedHashMap()
        if (v !is MutableMap<*, *>) throw Config.ConfigException("${where(node, key)}: $key must be a mapping")
        @Suppress("UNCHECKED_CAST")
        return v as MutableMap<String, Any?>
    }

    @JvmStatic
    fun asMap(v: Any?): MutableMap<String, Any?> {
        if (v == null) return LinkedHashMap()
        if (v !is MutableMap<*, *>) throw Config.ConfigException("expected a mapping, got ${v.javaClass.simpleName} '$v'")
        @Suppress("UNCHECKED_CAST")
        return v as MutableMap<String, Any?>
    }

    @JvmStatic
    fun list(node: Map<String, Any?>, key: String): List<Any?> {
        val v = node[key] ?: return emptyList()
        if (v is List<*>) return ArrayList(v)
        throw Config.ConfigException("${where(node, key)}: $key must be a list")
    }

    @JvmStatic
    fun stringList(node: Map<String, Any?>, key: String): MutableList<String> = list(node, key).mapTo(ArrayList()) { it.toString() }

    @JvmStatic
    fun string(node: Map<String, Any?>, key: String, fallback: String?): String? = node[key]?.toString() ?: fallback

    @JvmStatic
    fun required(node: Map<String, Any?>, key: String, what: String): String =
        node[key]?.toString() ?: throw Config.ConfigException("${where(node)}: $what needs '$key'")

    @JvmStatic
    fun bool(node: Map<String, Any?>, key: String, fallback: Boolean): Boolean {
        val v = node[key] ?: return fallback
        if (v is Boolean) return v
        return when (v.toString().trim { it <= ' ' }) {
            "true" -> true
            "false" -> false
            else -> throw Config.ConfigException("${where(node, key)}: $key must be true or false, got '$v'")
        }
    }

    @JvmStatic
    fun integer(node: Map<String, Any?>, key: String, fallback: Int): Int {
        val v = node[key] ?: return fallback
        if (v is Number) return v.toInt()
        return v.toString().trim { it <= ' ' }.toIntOrNull()
            ?: throw Config.ConfigException("${where(node, key)}: $key must be a whole number, got '$v'")
    }

    @JvmStatic
    fun allow(node: Map<String, Any?>, what: String, allowed: Collection<String>) {
        for (key in node.keys) {
            if (key !in allowed) throw Config.ConfigException("${where(node, key)}: '$key' is not a known key in $what (known: ${allowed.joinToString(", ")})")
        }
    }

    @JvmStatic
    fun merge(base: Map<String, Any?>, over: Map<String, Any?>): MutableMap<String, Any?> {
        val out = LinkedHashMap(base)
        inherit(out, base)
        inherit(out, over)
        for ((key, value) in over) {
            val existing = out[key]
            when {
                value == null -> out.remove(key)
                existing is Map<*, *> && value is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    out[key] = merge(existing as Map<String, Any?>, value as Map<String, Any?>)
                }
                else -> out[key] = value
            }
        }
        return out
    }
}
