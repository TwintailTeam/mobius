package app.twintaillauncher.mobius.manifest

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.lang.Expr
import app.twintaillauncher.mobius.lang.Parser
import app.twintaillauncher.mobius.net.Provider
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import java.util.Base64
import java.util.regex.Pattern

class Generator(private val provider: Provider) {
    fun render(game: Provider.Entry): DynamicMessage =
        message(Encoder.descriptorFor(Config.load().repository(game.repository)), provider.schema(), Ctx(game, game.primaryId, null, null, null, null))

    private fun message(type: Descriptors.Descriptor, node: Map<String, Any?>, ctx: Ctx): DynamicMessage {
        val out = DynamicMessage.newBuilder(type)
        for ((key, value) in node) {
            if (key in SKIP || value == null) continue
            val fd = type.findFieldByName(key) ?: throw Config.ConfigException("${Yml.where(node, key)}: ${type.name} has no field '$key'")
            val oneof = fd.realContainingOneof
            if (oneof != null && out.hasOneof(oneof)) continue
            try {
                bind(out, fd, value, ctx)
            } catch (ex: RuntimeException) {
                if (ex !is Config.ConfigException && ex !is IllegalArgumentException && ex !is IllegalStateException) throw ex
                val message = ex.message ?: ex.toString()
                if (LOCATED.matcher(message).matches()) throw ex
                val from = if (value is String) " (\"$value\")" else ""
                throw Config.ConfigException("${Yml.where(node, key)}: $key$from: $message", ex)
            }
        }
        fillOptional(out, type)
        return out.build()
    }

    private fun bind(out: DynamicMessage.Builder, fd: Descriptors.FieldDescriptor, spec: Any, ctx: Ctx) {
        val isMessage = fd.javaType == Descriptors.FieldDescriptor.JavaType.MESSAGE
        if (spec is Map<*, *> && isMessage && !Schema.isValue(spec)) {
            @Suppress("UNCHECKED_CAST")
            val node = spec as Map<String, Any?>
            if (fd.isRepeated) {
                list(out, fd, node, ctx)
                return
            }
            if (!passes(node["when"], ctx)) return
            val built = message(fd.messageType, node, ctx)
            if (built.allFields.isNotEmpty()) out.setField(fd, built)
            return
        }
        val values = resolve(spec, ctx) ?: return
        if (fd.isRepeated) {
            for (v in flat(values)) out.addRepeatedField(fd, convert(fd, v))
            return
        }
        if (values.isEmpty()) {
            if (isMessage) out.setField(fd, structural(fd.messageType, JsonObject()))
            return
        }
        out.setField(fd, convert(fd, values.first()))
    }

    private fun list(out: DynamicMessage.Builder, fd: Descriptors.FieldDescriptor, node: Map<String, Any?>, ctx: Ctx) {
        if (!passes(node["when"], ctx)) return
        val type = fd.messageType
        if ("items" in node) {
            for (item in Yml.list(node, "items")) {
                val element = Yml.asMap(item)
                if (!passes(element["when"], ctx)) continue
                out.addRepeatedField(fd, message(type, element, ctx))
            }
            return
        }
        for (element in iterate(node, ctx)) {
            if (!passes(node["filter"], element)) continue
            out.addRepeatedField(fd, message(type, node, element))
        }
    }

    private fun iterate(node: Map<String, Any?>, ctx: Ctx): List<Ctx> {
        val each = expr(node["each"].toString(), ctx)
        if (each is Expr.Path && each.context && each.head == "servers" && each.steps.isEmpty()) {
            return ctx.game.servers.map { Ctx(ctx.game, it.id, it, null, null, null) }
        }
        val expand = node["expand"]
        val out = ArrayList<Ctx>()
        if (expand != null) {
            for (outer in flat(Eval.values(each, ctx))) {
                val scope = ctx.at(outer, null, outer)
                for ((key, inner) in keyed(expr(expand.toString(), scope), scope)) out.add(ctx.at(inner, key, outer))
            }
            return out
        }
        for ((key, element) in keyed(each, ctx)) out.add(ctx.at(element, key, ctx.current))
        return out
    }

    private fun keyed(value: Expr.Value, ctx: Ctx): List<Pair<String?, JsonElement>> {
        if (value is Expr.Path && value.endsWithAll()) {
            val parents = Eval.values(value.withoutLast(), ctx)
            if (parents.isNotEmpty() && parents.first().isJsonObject) {
                return parents.first().asJsonObject.entrySet().sortedBy { it.key }.filter { !it.value.isJsonNull }.map { it.key to it.value }
            }
        }
        return flat(Eval.values(value, ctx)).map { null to it }
    }

    private fun passes(condition: Any?, ctx: Ctx): Boolean {
        if (condition == null) return true
        if (condition is List<*>) return condition.all { passes(it, ctx) }
        return Eval.test(Parser.condition(Parser.expand(condition.toString(), ctx.game.vars)!!), ctx)
    }

    private fun expr(text: String, ctx: Ctx): Expr.Value = Parser.value(Parser.expand(text, ctx.game.vars)!!)

    private fun resolve(spec: Any, ctx: Ctx): List<JsonElement>? {
        if (spec is String) return Eval.values(expr(spec, ctx), ctx)
        if (spec is Number || spec is Boolean) return listOf(Eval.json(spec))
        if (spec !is Map<*, *>) throw Config.ConfigException("cannot read '$spec' as a value")
        @Suppress("UNCHECKED_CAST")
        val node = spec as Map<String, Any?>
        if (!passes(node["when"], ctx)) return if ("else" in node) listOf(constant(node["else"], ctx)) else null

        val found = when {
            "const" in node -> {
                val c = constant(node["const"], ctx)
                if (c.isJsonArray) flat(listOf(c)) else listOf(c)
            }
            "join" in node -> {
                val joined = Eval.join(Parser.template(Parser.expand(node["join"].toString(), ctx.game.vars)!!), ctx)
                if (joined == null) emptyList() else listOf(JsonPrimitive(joined))
            }
            "sum" in node -> sum(flat(Eval.values(expr(node["sum"].toString(), ctx), ctx)))
            else -> Eval.values(expr(node["from"].toString(), ctx), ctx)
        }
        if (found.isEmpty()) return if ("else" in node) listOf(constant(node["else"], ctx)) else emptyList()
        return found.map { transform(it, node, ctx) }
    }

    private fun transform(value: JsonElement, node: Map<String, Any?>, ctx: Ctx): JsonElement {
        if (!value.isJsonPrimitive) return value
        var text = value.asString
        var changed = false
        for ((pattern, replacement) in Yml.map(node, "replace")) {
            val regex = Parser.expand(pattern, ctx.game.vars)!!
            val with = Parser.expand(replacement?.toString() ?: "", ctx.game.vars)
            text = Pattern.compile(regex).matcher(text).replaceAll(with)
            changed = true
        }
        val extract = node["extract"]
        if (extract != null) {
            var regex: String
            var `as`: String? = null
            if (extract is Map<*, *>) {
                val r = Yml.asMap(extract)
                Yml.allow(r, "extract", listOf("regex", "as"))
                regex = Yml.required(r, "regex", "extract")
                `as` = Yml.string(r, "as", null)
            } else {
                regex = extract.toString()
            }
            text = extract(Parser.expand(regex, ctx.game.vars)!!, `as`?.let { Parser.expand(it, ctx.game.vars) }, text)
            changed = true
        }
        val out = if (changed) JsonPrimitive(text) else value
        val mapping = Yml.map(node, "map")
        if (mapping.isNotEmpty()) {
            for ((from, to) in mapping as Map<*, *>) if (from.toString() == text) return constant(to, ctx)
            if ("else" in node) return constant(node["else"], ctx)
        }
        return out
    }

    private inner class Ctx(
        val game: Provider.Entry,
        private val sourceKey: String,
        private val server: Provider.Server?,
        val current: JsonElement?,
        private val key: String?,
        private val parent: JsonElement?,
    ) : Eval.Scope {
        fun at(element: JsonElement?, key: String?, parent: JsonElement?) = Ctx(game, sourceKey, server, element, key, parent)

        override fun hasSource(name: String) = provider.hasSource(name)

        override fun source(name: String): JsonElement? = provider.source(name)[sourceKey]

        override fun current() = current

        override fun context(name: String): JsonElement? = when (name) {
            "this" -> current
            "parent" -> parent
            "key" -> key?.let { JsonPrimitive(it) }
            "servers" -> throw Config.ConfigException("@servers only works as each: \"@servers\"")
            else -> provider.context(name, game, server)
        }
    }

    companion object {
        private val SKIP = setOf("when", "each", "expand", "filter", "items", "extends", "templates")
        private val LOCATED = Pattern.compile("^\\S+\\.yml:\\d+: .*", Pattern.DOTALL)

        fun extract(regex: String, `as`: String?, text: String): String {
            val m = Pattern.compile(regex).matcher(text)
            if (!m.find()) return ""
            if (`as` == null) return if (m.groupCount() >= 1 && m.group(1) != null) m.group(1) else m.group()
            var out: String = `as`
            for (i in m.groupCount() downTo 0) out = out.replace("\$$i", m.group(i) ?: "")
            return out
        }

        private fun flat(values: List<JsonElement>): List<JsonElement> {
            if (values.size != 1 || !values.first().isJsonArray) return values
            return values.first().asJsonArray.toList()
        }

        private fun sum(values: List<JsonElement>): List<JsonElement> {
            if (values.isEmpty()) return emptyList()
            var total = 0L
            for (e in values) if (e.isJsonPrimitive && !e.asString.javaBlank()) total += e.asString.javaTrim().toLong()
            return listOf(JsonPrimitive(total.toString()))
        }

        private fun constant(value: Any?, ctx: Generator.Ctx): JsonElement = Eval.json(Parser.deep(value, ctx.game.vars))

        private fun convert(fd: Descriptors.FieldDescriptor, value: JsonElement): Any = when (fd.javaType) {
            Descriptors.FieldDescriptor.JavaType.MESSAGE -> {
                if (!value.isJsonObject) throw Config.ConfigException("${fd.name} needs an object for ${fd.messageType.name}, got $value")
                structural(fd.messageType, value.asJsonObject)
            }
            Descriptors.FieldDescriptor.JavaType.ENUM -> {
                val name = scalar(fd, value)
                fd.enumType.findValueByName(name)
                    ?: throw Config.ConfigException("'$name' is not a ${fd.enumType.name} (values: ${fd.enumType.values.joinToString(", ") { it.name }})")
            }
            Descriptors.FieldDescriptor.JavaType.STRING -> scalar(fd, value)
            Descriptors.FieldDescriptor.JavaType.BOOLEAN -> {
                if (value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) {
                    value.asBoolean
                } else {
                    when (val text = scalar(fd, value).javaTrim()) {
                        "true", "1" -> true
                        "false", "0", "" -> false
                        else -> throw Config.ConfigException("${fd.name} is a bool, got '$text'")
                    }
                }
            }
            Descriptors.FieldDescriptor.JavaType.INT -> {
                val text = scalar(fd, value).javaTrim()
                val unsigned = fd.type == Descriptors.FieldDescriptor.Type.UINT32 || fd.type == Descriptors.FieldDescriptor.Type.FIXED32
                if (text.isEmpty()) 0 else if (unsigned) Integer.parseUnsignedInt(text) else text.toInt()
            }
            Descriptors.FieldDescriptor.JavaType.LONG -> {
                val text = scalar(fd, value).javaTrim()
                val unsigned = fd.type == Descriptors.FieldDescriptor.Type.UINT64 || fd.type == Descriptors.FieldDescriptor.Type.FIXED64
                if (text.isEmpty()) 0L else if (unsigned) java.lang.Long.parseUnsignedLong(text) else text.toLong()
            }
            Descriptors.FieldDescriptor.JavaType.FLOAT -> scalar(fd, value).javaTrim().toFloat()
            Descriptors.FieldDescriptor.JavaType.DOUBLE -> scalar(fd, value).javaTrim().toDouble()
            Descriptors.FieldDescriptor.JavaType.BYTE_STRING -> ByteString.copyFrom(Base64.getDecoder().decode(scalar(fd, value).javaTrim()))
            else -> throw Config.ConfigException("cannot write into ${fd.fullName}")
        }

        private fun scalar(fd: Descriptors.FieldDescriptor, value: JsonElement): String {
            if (!value.isJsonPrimitive) throw Config.ConfigException("${fd.name} takes a single value, got $value")
            return value.asString
        }

        fun structural(type: Descriptors.Descriptor, json: JsonObject): DynamicMessage {
            val out = DynamicMessage.newBuilder(type)
            for ((key, value) in json.entrySet()) {
                if (value.isJsonNull) continue
                val fd = type.findFieldByName(key)
                    ?: throw Config.ConfigException("${type.name} has no field '$key' (fields: ${type.fields.joinToString(", ") { it.name }})")
                if (fd.isRepeated) {
                    for (item in flat(listOf(value))) out.addRepeatedField(fd, convert(fd, item))
                } else {
                    out.setField(fd, convert(fd, value))
                }
            }
            fillOptional(out, type)
            return out.build()
        }

        private fun fillOptional(out: DynamicMessage.Builder, type: Descriptors.Descriptor) {
            for (fd in type.fields) {
                if (fd.isRepeated || !fd.hasPresence() || fd.javaType == Descriptors.FieldDescriptor.JavaType.MESSAGE) continue
                if (fd.realContainingOneof != null || out.hasField(fd)) continue
                out.setField(fd, fd.defaultValue)
            }
        }
    }
}
