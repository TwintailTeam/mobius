package app.twintaillauncher.mobius.manifest

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Expr
import app.twintaillauncher.mobius.lang.Parser
import com.google.protobuf.Descriptors
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale

object Schema {
    val TOP = setOf("extends", "templates")
    val VALUE_KEYS = setOf("from", "const", "join", "sum", "when", "else", "map", "replace", "extract")
    val VALUE_STARTS = setOf("from", "const", "join", "sum")
    val LIST_KEYS = setOf("each", "expand", "filter", "when", "items")
    private val STATIC_ALWAYS = setOf("display_name")
    private val STATIC_ROOTS: MutableMap<Map<String, Any?>, Set<String>> = Collections.synchronizedMap(IdentityHashMap())

    fun load(config: Config, file: String, repository: Map<String, Any?>): MutableMap<String, Any?> {
        if (!config.exists(file)) throw Config.ConfigException("no schema at $file")
        val schema = resolve(config, file, ArrayList())
        val root = Encoder.descriptorFor(repository)
        message(root, schema, true)
        val roots = LinkedHashSet(STATIC_ALWAYS)
        collect(schema, roots)
        STATIC_ROOTS[schema] = roots
        return schema
    }

    private fun resolve(config: Config, file: String, chain: MutableList<String>): MutableMap<String, Any?> {
        if (file in chain) throw Config.ConfigException("$file: extends loops back on itself (${chain.joinToString(" -> ")})")
        chain.add(file)
        val own = config.read(file)
        val base = Yml.string(own, "extends", null) ?: return own
        val baseFile = "schemas/" + base + if (base.endsWith(".yml")) "" else ".yml"
        if (!config.exists(baseFile)) throw Config.ConfigException("${Yml.where(own, "extends")}: no schema $baseFile to extend")
        val merged = Yml.merge(resolve(config, baseFile, chain), own)
        merged.remove("extends")
        return merged
    }

    fun isValue(node: Map<*, *>): Boolean = VALUE_STARTS.any { node.containsKey(it) }

    private fun message(type: Descriptors.Descriptor, node: Map<String, Any?>, top: Boolean) {
        for ((key, value) in node) {
            if (top && key in TOP) continue
            if (key == "when" || value == null) continue
            val fd = type.findFieldByName(key)
                ?: throw Config.ConfigException("${Yml.where(node, key)}: ${type.name} has no field '$key' (fields: ${fields(type)})")
            field(fd, value, node, key)
        }
    }

    private fun field(fd: Descriptors.FieldDescriptor, spec: Any, parent: Map<String, Any?>, key: String) {
        val isMessage = fd.javaType == Descriptors.FieldDescriptor.JavaType.MESSAGE
        if (spec is List<*>) {
            throw Config.ConfigException("${Yml.where(parent, key)}: $key takes a value, a { from: } block" + (if (isMessage) " or a block of fields" else "") + ", not a list (use const: for a fixed list)")
        }
        if (spec !is Map<*, *>) return
        @Suppress("UNCHECKED_CAST")
        val m = spec as Map<String, Any?>
        if (isValue(m)) {
            Yml.allow(m, key, VALUE_KEYS)
            return
        }
        if (!isMessage) throw Config.ConfigException("${Yml.where(parent, key)}: $key is a ${fd.type.name.lowercase(Locale.getDefault())}, so its block needs from:, const:, join: or sum:")
        if (!fd.isRepeated) {
            message(fd.messageType, m, false)
            return
        }
        if ("items" in m) {
            for (k in m.keys) {
                if (k != "items" && k != "when") throw Config.ConfigException("${Yml.where(m, k)}: a list with items: takes only when: next to it, '$k' belongs inside an item")
            }
            for (item in Yml.list(m, "items")) message(fd.messageType, Yml.asMap(item), false)
            return
        }
        if ("each" !in m) throw Config.ConfigException("${Yml.where(parent, key)}: $key is a list of ${fd.messageType.name}, so it needs each:, items:, or a value")
        val fields = LinkedHashMap(m)
        for (k in LIST_KEYS) fields.remove(k)
        Yml.inherit(fields, m)
        message(fd.messageType, fields, false)
    }

    private fun fields(type: Descriptors.Descriptor): String = type.fields.joinToString(", ") { it.name }

    private fun collect(node: Any?, roots: MutableSet<String>) {
        if (node !is Map<*, *>) return
        for ((key, value) in node) {
            when (key) {
                "extends", "templates", "const", "else", "map", "replace", "extract" -> {}
                "when", "filter" -> {
                    if (value is List<*>) for (c in value) statics(Parser.condition(neutral(c)), roots)
                    else if (value != null) statics(Parser.condition(neutral(value)), roots)
                }
                "join" -> statics(Parser.template(neutral(value)), roots)
                "items" -> if (value is List<*>) for (item in value) collect(item, roots)
                else -> if (value is String) statics(Parser.value(neutral(value)), roots) else collect(value, roots)
            }
        }
    }

    private fun neutral(text: Any?): String = Parser.substitute(text.toString()) { "v" }

    private fun statics(node: Any?, roots: MutableSet<String>) {
        when (node) {
            is Expr.Alt -> node.options.forEach { statics(it, roots) }
            is Expr.Path -> {
                if (node.context && node.head == "static") {
                    roots.add(node.steps.takeWhile { it is Expr.Field }.joinToString(".") { (it as Expr.Field).name })
                }
                for (step in node.steps) if (step is Expr.Filter) step.tests.forEach { statics(it.value, roots) }
            }
            is Expr.Template -> node.parts.forEach { statics(it, roots) }
            is Expr.Any -> node.options.forEach { statics(it, roots) }
            is Expr.Every -> node.parts.forEach { statics(it, roots) }
            is Expr.Not -> statics(node.inner, roots)
            is Expr.Exists -> statics(node.value, roots)
            is Expr.Compare -> statics(node.value, roots)
            is Expr.Matches -> statics(node.value, roots)
            else -> {}
        }
    }

    fun checkStatics(statics: Map<String, Any?>, schema: Map<String, Any?>) = check(statics, "", STATIC_ROOTS[schema] ?: emptySet())

    private fun check(node: Map<String, Any?>, prefix: String, used: Set<String>) {
        for ((key, value) in node) {
            val path = prefix + key
            var whole = false
            var inside = false
            for (ref in used) {
                if (ref.isEmpty() || ref == path || path.startsWith("$ref.")) whole = true
                if (ref.startsWith("$path.")) inside = true
            }
            if (whole) continue
            if (inside && value is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                check(value as Map<String, Any?>, "$path.", used)
                continue
            }
            val parent = if (prefix.isEmpty()) "" else prefix.substring(0, prefix.length - 1)
            val near = used.filter { ref ->
                if (prefix.isEmpty()) '.' !in ref else ref.startsWith("$parent.") && ref.indexOf('.', parent.length + 1) < 0
            }
            throw Config.ConfigException("${Yml.where(node, key)}: '$path' is not read by the schema, so it would be ignored" + (if (near.isEmpty()) "" else " (read here: ${near.joinToString(", ")})"))
        }
    }
}
