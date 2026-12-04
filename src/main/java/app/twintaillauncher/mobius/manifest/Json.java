package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.lang.Eval;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;

import java.util.Base64;
import java.util.List;
import java.util.Map;

public final class Json {
    private Json() { }

    public static String text(JsonElement root, String path) {
        JsonElement value = root == null ? null : Eval.first(path, root);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }

    public static List<JsonElement> select(JsonElement root, String path) {
        return root == null ? List.of() : Eval.select(path, root);
    }

    public static JsonObject object(JsonElement root, String path) {
        JsonElement value = root == null ? null : Eval.first(path, root);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    public static DynamicMessage message(Descriptors.Descriptor type, JsonObject json) {
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(type);
        for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
            Descriptors.FieldDescriptor field = type.findFieldByName(entry.getKey());
            if (field == null) continue;
            if (field.isRepeated()) {
                if (!entry.getValue().isJsonArray()) continue;
                for (JsonElement item : entry.getValue().getAsJsonArray()) {
                    Object value = value(field, item);
                    if (value != null) builder.addRepeatedField(field, value);
                }
                continue;
            }
            Object value = value(field, entry.getValue());
            if (value != null) builder.setField(field, value);
        }
        return builder.build();
    }

    public static Object value(Descriptors.FieldDescriptor field, JsonElement json) {
        if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            return json.isJsonObject() ? message(field.getMessageType(), json.getAsJsonObject()) : null;
        }
        if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
            return json.isJsonPrimitive() ? field.getEnumType().findValueByName(json.getAsString()) : null;
        }
        if (!json.isJsonPrimitive()) return null;
        return switch (field.getJavaType()) {
            case STRING -> json.getAsString();
            case BOOLEAN -> json.getAsBoolean();
            case INT -> json.getAsInt();
            case LONG -> json.getAsLong();
            case DOUBLE -> json.getAsDouble();
            case FLOAT -> json.getAsFloat();
            default -> null;
        };
    }

    public static JsonObject of(Message message) {
        JsonObject out = new JsonObject();
        for (Map.Entry<Descriptors.FieldDescriptor, Object> e : message.getAllFields().entrySet()) {
            Descriptors.FieldDescriptor field = e.getKey();
            if (field.isRepeated()) {
                JsonArray array = new JsonArray();
                for (Object item : (List<?>) e.getValue()) array.add(element(field, item));
                out.add(field.getName(), array);
            } else {
                out.add(field.getName(), element(field, e.getValue()));
            }
        }
        return out;
    }

    private static JsonElement element(Descriptors.FieldDescriptor field, Object value) {
        return switch (field.getJavaType()) {
            case MESSAGE -> of((Message) value);
            case ENUM -> new JsonPrimitive(((Descriptors.EnumValueDescriptor) value).getName());
            case LONG -> new JsonPrimitive(String.valueOf(value));
            case BOOLEAN -> new JsonPrimitive((Boolean) value);
            case INT, FLOAT, DOUBLE -> new JsonPrimitive((Number) value);
            case BYTE_STRING -> new JsonPrimitive(Base64.getEncoder().encodeToString(((ByteString) value).toByteArray()));
            default -> new JsonPrimitive(String.valueOf(value));
        };
    }
}
