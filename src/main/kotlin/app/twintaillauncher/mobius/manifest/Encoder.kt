package app.twintaillauncher.mobius.manifest

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Expr
import app.twintaillauncher.mobius.lang.Parser
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdInputStream
import com.google.protobuf.DescriptorProtos
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import com.google.protobuf.Message
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

object Encoder {
    private const val DESCRIPTOR_SET = "mobius.desc"
    private var messages: Map<String, Descriptors.Descriptor>? = null

    @Synchronized
    fun descriptorFor(messageName: String): Descriptors.Descriptor {
        val all = messages ?: loadDescriptors().also { messages = it }
        return all[messageName] ?: throw Config.ConfigException("no compiled message '$messageName', is it declared in proto/?")
    }

    fun descriptorFor(repository: Map<String, Any?>): Descriptors.Descriptor = descriptorFor(Yml.string(repository, "message", "TwintailManifest")!!)

    fun appendPrevious(message: DynamicMessage, repository: String, file: Path, flags: Map<String, String>): DynamicMessage {
        if ("fresh" in flags || !Files.exists(file)) return message
        val rule = Yml.map(Config.load().repository(repository), "append")
        return append(message, decode(message.descriptorForType, Files.readAllBytes(file)), rule)
    }

    private fun loadDescriptors(): Map<String, Descriptors.Descriptor> = try {
        val stream = openDescriptorSet() ?: throw Config.ConfigException("$DESCRIPTOR_SET missing from the jar; run the build")
        stream.use {
            val set = DescriptorProtos.FileDescriptorSet.parseFrom(it)
            val byName = LinkedHashMap<String, DescriptorProtos.FileDescriptorProto>()
            for (file in set.fileList) byName[file.name] = file
            val built = HashMap<String, Descriptors.FileDescriptor>()
            val out = LinkedHashMap<String, Descriptors.Descriptor>()
            for (name in byName.keys) {
                for (descriptor in build(name, byName, built).messageTypes) collect(descriptor, out)
            }
            out
        }
    } catch (e: IOException) {
        throw UncheckedIOException(e)
    } catch (e: Descriptors.DescriptorValidationException) {
        throw Config.ConfigException("descriptor set is not valid: ${e.message}", e)
    }

    private fun build(
        name: String,
        byName: Map<String, DescriptorProtos.FileDescriptorProto>,
        built: MutableMap<String, Descriptors.FileDescriptor>,
    ): Descriptors.FileDescriptor {
        built[name]?.let { return it }
        val file = byName[name] ?: throw Config.ConfigException("descriptor set is missing dependency $name")
        val deps = Array(file.dependencyCount) { build(file.getDependency(it), byName, built) }
        return Descriptors.FileDescriptor.buildFrom(file, deps).also { built[name] = it }
    }

    private fun collect(descriptor: Descriptors.Descriptor, out: MutableMap<String, Descriptors.Descriptor>) {
        out[descriptor.fullName] = descriptor
        for (nested in descriptor.nestedTypes) collect(nested, out)
    }

    private fun openDescriptorSet(): InputStream? {
        val external = Config.besideJar(DESCRIPTOR_SET)
        if (external != null) return Files.newInputStream(external)
        return Encoder::class.java.classLoader.getResourceAsStream(DESCRIPTOR_SET)
    }

    fun append(fresh: DynamicMessage, previous: DynamicMessage, rule: Map<String, Any?>): DynamicMessage {
        if (rule.isEmpty()) return fresh
        Yml.allow(rule, "append", listOf("field", "key", "max"))
        return appendAt(fresh, previous, fieldPath(Yml.required(rule, "field", "append")), 0, Yml.required(rule, "key", "append"), Yml.integer(rule, "max", 0))
    }

    private fun fieldPath(field: String): List<String> {
        val path = Parser.value(field)
        if (path !is Expr.Path || path.context) throw Config.ConfigException("append: field must be a plain dotted path, got '$field'")
        return listOf(path.head) + path.steps.map {
            (it as? Expr.Field)?.name ?: throw Config.ConfigException("append: field must be a plain dotted path, got '$field'")
        }
    }

    private fun appendAt(fresh: DynamicMessage, previous: DynamicMessage, path: List<String>, depth: Int, key: String, max: Int): DynamicMessage {
        val f = fresh.descriptorForType.findFieldByName(path[depth])
            ?: throw Config.ConfigException("append: ${fresh.descriptorForType.fullName} has no field '${path[depth]}'")
        if (depth < path.size - 1) {
            if (!fresh.hasField(f) || !previous.hasField(f)) return fresh
            val merged = appendAt(fresh.getField(f) as DynamicMessage, previous.getField(f) as DynamicMessage, path, depth + 1, key, max)
            return fresh.toBuilder().setField(f, merged).build()
        }
        if (!f.isRepeated) throw Config.ConfigException("append: '${path.joinToString(".")}' is not a repeated field")
        val keyField = f.messageType.findFieldByName(key)
            ?: throw Config.ConfigException("append: entries of '${f.name}' have no field '$key'")

        val seen = LinkedHashSet<String>()
        for (i in 0 until fresh.getRepeatedFieldCount(f)) seen.add(keyOf(fresh.getRepeatedField(f, i), keyField))

        val out = fresh.toBuilder()
        for (i in 0 until previous.getRepeatedFieldCount(f)) {
            val entry = previous.getRepeatedField(f, i)
            if (!seen.add(keyOf(entry, keyField))) continue
            if (max > 0 && out.getRepeatedFieldCount(f) >= max) break
            out.addRepeatedField(f, entry)
        }
        return out.build()
    }

    private fun keyOf(entry: Any, keyField: Descriptors.FieldDescriptor): String = if (entry is Message) entry.getField(keyField).toString() else ""

    fun decode(descriptor: Descriptors.Descriptor, ttm: ByteArray): DynamicMessage =
        ZstdInputStream(ByteArrayInputStream(ttm)).use { DynamicMessage.parseFrom(descriptor, it.readAllBytes()) }

    fun compress(serialized: ByteArray, level: Int): ByteArray = Zstd.compress(serialized, level)
}
