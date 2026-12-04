package app.twintaillauncher.mobius.manifest

import app.twintaillauncher.mobius.lang.Eval
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import com.google.protobuf.Message
import java.util.Base64

internal fun String.javaTrim(): String = trim { it <= ' ' }

internal fun String.javaBlank(): Boolean = all { Character.isWhitespace(it) }

object Json {
    fun text(root: JsonElement?, path: String): String {
        val value = if (root == null) null else Eval.first(path, root)
        return if (value == null || !value.isJsonPrimitive) "" else value.asString
    }

    fun select(root: JsonElement?, path: String): List<JsonElement> = if (root == null) emptyList() else Eval.select(path, root)

    fun obj(root: JsonElement?, path: String): JsonObject? {
        val value = if (root == null) null else Eval.first(path, root)
        return if (value != null && value.isJsonObject) value.asJsonObject else null
    }

    fun message(type: Descriptors.Descriptor, json: JsonObject): DynamicMessage {
        val builder = DynamicMessage.newBuilder(type)
        for ((key, element) in json.entrySet()) {
            val field = type.findFieldByName(key) ?: continue
            if (field.isRepeated) {
                if (!element.isJsonArray) continue
                for (item in element.asJsonArray) value(field, item)?.let { builder.addRepeatedField(field, it) }
                continue
            }
            value(field, element)?.let { builder.setField(field, it) }
        }
        return builder.build()
    }

    fun value(field: Descriptors.FieldDescriptor, json: JsonElement): Any? {
        if (field.javaType == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            return if (json.isJsonObject) message(field.messageType, json.asJsonObject) else null
        }
        if (field.javaType == Descriptors.FieldDescriptor.JavaType.ENUM) {
            return if (json.isJsonPrimitive) field.enumType.findValueByName(json.asString) else null
        }
        if (!json.isJsonPrimitive) return null
        return when (field.javaType) {
            Descriptors.FieldDescriptor.JavaType.STRING -> json.asString
            Descriptors.FieldDescriptor.JavaType.BOOLEAN -> json.asBoolean
            Descriptors.FieldDescriptor.JavaType.INT -> json.asInt
            Descriptors.FieldDescriptor.JavaType.LONG -> json.asLong
            Descriptors.FieldDescriptor.JavaType.DOUBLE -> json.asDouble
            Descriptors.FieldDescriptor.JavaType.FLOAT -> json.asFloat
            else -> null
        }
    }

    fun of(message: Message): JsonObject {
        val out = JsonObject()
        for ((field, value) in message.allFields) {
            if (field.isRepeated) {
                val array = JsonArray()
                for (item in value as List<*>) array.add(element(field, item!!))
                out.add(field.name, array)
            } else {
                out.add(field.name, element(field, value))
            }
        }
        return out
    }

    private fun element(field: Descriptors.FieldDescriptor, value: Any): JsonElement = when (field.javaType) {
        Descriptors.FieldDescriptor.JavaType.MESSAGE -> of(value as Message)
        Descriptors.FieldDescriptor.JavaType.ENUM -> JsonPrimitive((value as Descriptors.EnumValueDescriptor).name)
        Descriptors.FieldDescriptor.JavaType.LONG -> JsonPrimitive(value.toString())
        Descriptors.FieldDescriptor.JavaType.BOOLEAN -> JsonPrimitive(value as Boolean)
        Descriptors.FieldDescriptor.JavaType.INT, Descriptors.FieldDescriptor.JavaType.FLOAT, Descriptors.FieldDescriptor.JavaType.DOUBLE -> JsonPrimitive(value as Number)
        Descriptors.FieldDescriptor.JavaType.BYTE_STRING -> JsonPrimitive(Base64.getEncoder().encodeToString((value as ByteString).toByteArray()))
        else -> JsonPrimitive(value.toString())
    }
}
