package app.twintaillauncher.mobius.lang

import app.twintaillauncher.mobius.config.Config
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

object Eval {
    interface Scope {
        fun hasSource(name: String): Boolean

        fun source(name: String): JsonElement?

        fun current(): JsonElement?

        fun context(name: String): JsonElement?
    }

    class Element(private val value: JsonElement?) : Scope {
        override fun hasSource(name: String) = false

        override fun source(name: String): JsonElement? = null

        override fun current() = value

        override fun context(name: String) = if (name == "this") value else null
    }

    @JvmStatic
    fun select(expression: String, root: JsonElement?): List<JsonElement> = values(Parser.value(expression), Element(root))

    @JvmStatic
    fun first(expression: String, root: JsonElement?): JsonElement? = select(expression, root).firstOrNull()

    @JvmStatic
    fun values(value: Expr.Value, scope: Scope): List<JsonElement> = when (value) {
        is Expr.Lit -> listOf(value.value)
        is Expr.Alt -> alternatives(value, scope)
        is Expr.Path -> path(value, scope)
    }

    @JvmStatic
    fun first(value: Expr.Value, scope: Scope): JsonElement? = values(value, scope).firstOrNull()

    @JvmStatic
    fun text(value: Expr.Value, scope: Scope): String {
        val v = first(value, scope)
        return if (v == null || !v.isJsonPrimitive) "" else v.asString
    }

    private fun alternatives(alt: Expr.Alt, scope: Scope): List<JsonElement> {
        for (option in alt.options) {
            val found = values(option, scope)
            if (option is Expr.Lit) return found
            val blank = found.size == 1 && found[0].isJsonPrimitive && found[0].asString.isEmpty()
            if (found.isNotEmpty() && !blank) return found
        }
        return emptyList()
    }

    private fun path(path: Expr.Path, scope: Scope): List<JsonElement> = when {
        path.context -> walk(scope.context(path.head), path.steps, scope)
        scope.hasSource(path.head) -> walk(scope.source(path.head), path.steps, scope)
        scope.current() != null -> walk(scope.current(), listOf(Expr.Field(path.head)) + path.steps, scope)
        else -> throw Config.ConfigException("'${path.head}' is not a source, and there is no element here to read it from")
    }

    @JvmStatic
    fun walk(root: JsonElement?, steps: List<Expr.Step>, scope: Scope): List<JsonElement> {
        var current: List<JsonElement> = if (root != null && !root.isJsonNull) listOf(root) else emptyList()
        for (step in steps) {
            val next = mutableListOf<JsonElement>()
            for (element in current) apply(step, element, next, scope)
            current = next
            if (current.isEmpty()) break
        }
        return current
    }

    private fun apply(step: Expr.Step, input: JsonElement, out: MutableList<JsonElement>, scope: Scope) {
        when (step) {
            is Expr.Field -> {
                if (!input.isJsonObject) return
                val v = input.asJsonObject.get(step.name)
                if (v != null && !v.isJsonNull) out.add(v)
            }
            is Expr.Index -> {
                if (!input.isJsonArray) return
                val array = input.asJsonArray
                if (step.index < array.size()) out.add(array.get(step.index))
            }
            Expr.All -> {
                if (input.isJsonArray) {
                    for (e in input.asJsonArray) if (!e.isJsonNull) out.add(e)
                } else if (input.isJsonObject) {
                    for ((_, v) in input.asJsonObject.entrySet()) if (!v.isJsonNull) out.add(v)
                }
            }
            is Expr.Filter -> {
                if (!input.isJsonArray) return
                val wanted = step.tests.map { render(it.value, scope) }
                for (e in input.asJsonArray) {
                    if (e.isJsonObject && keep(e.asJsonObject, step.tests, wanted)) out.add(e)
                }
            }
        }
    }

    private fun keep(element: JsonObject, tests: List<Expr.Test>, wanted: List<String>): Boolean {
        for ((i, test) in tests.withIndex()) {
            val want = wanted[i]
            val v = element.get(test.field)
            val have = if (v != null && v.isJsonPrimitive) v.asString else null
            val ok = when (test.op) {
                "=" -> want == have
                "!=" -> want != have
                "~=" -> want.isNotEmpty() && have != null && have.lowercase().contains(want.lowercase())
                "!~=" -> want.isNotEmpty() && (have == null || !have.lowercase().contains(want.lowercase()))
                "^=" -> want.isNotEmpty() && have != null && have.startsWith(want)
                "!^=" -> want.isNotEmpty() && (have == null || !have.startsWith(want))
                else -> false
            }
            if (!ok) return false
        }
        return true
    }

    @JvmStatic
    fun render(template: Expr.Template, scope: Scope): String {
        val out = StringBuilder()
        for (part in template.parts) {
            if (part is String) out.append(part) else out.append(text(part as Expr.Value, scope))
        }
        return out.toString()
    }

    @JvmStatic
    fun join(template: Expr.Template, scope: Scope): String? {
        val out = StringBuilder()
        for (part in template.parts) {
            if (part is String) {
                out.append(part)
                continue
            }
            val piece = text(part as Expr.Value, scope)
            if (piece.isEmpty()) return null
            out.append(piece)
        }
        return out.toString()
    }

    @JvmStatic
    fun test(cond: Expr.Cond, scope: Scope): Boolean = when (cond) {
        is Expr.Any -> cond.options.any { test(it, scope) }
        is Expr.Every -> cond.parts.all { test(it, scope) }
        is Expr.Not -> !test(cond.inner, scope)
        is Expr.Exists -> values(cond.value, scope).isEmpty() != cond.present
        is Expr.Compare -> values(cond.value, scope).any { it.isJsonPrimitive && it.asString == cond.literal } == cond.equal
        is Expr.Matches -> values(cond.value, scope).any { it.isJsonPrimitive && cond.pattern.matcher(it.asString).matches() }
    }

    @JvmStatic
    fun test(condition: String?, scope: Scope): Boolean = condition.isNullOrBlank() || test(Parser.condition(condition), scope)

    @JvmStatic
    fun json(value: Any?): JsonElement = when (value) {
        null -> JsonNull.INSTANCE
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is List<*> -> JsonArray().also { array -> value.forEach { array.add(json(it)) } }
        is Map<*, *> -> JsonObject().also { obj -> value.forEach { (k, v) -> obj.add(k.toString(), json(v)) } }
        else -> JsonPrimitive(value.toString())
    }
}
