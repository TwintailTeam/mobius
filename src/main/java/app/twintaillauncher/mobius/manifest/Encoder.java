package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.lang.Expr;
import app.twintaillauncher.mobius.lang.Parser;
import com.github.luben.zstd.Zstd;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public final class Encoder {
    private static final String DESCRIPTOR_SET = "mobius.desc";
    private static Map<String, Descriptors.Descriptor> messages;

    private Encoder() { }

    public static synchronized Descriptors.Descriptor descriptorFor(String messageName) {
        if (messages == null) messages = loadDescriptors();
        Descriptors.Descriptor descriptor = messages.get(messageName);
        if (descriptor == null) {
            throw new Config.ConfigException("no compiled message '" + messageName + "', is it declared in proto/?");
        }
        return descriptor;
    }

    private static Map<String, Descriptors.Descriptor> loadDescriptors() {
        try (InputStream in = openDescriptorSet()) {
            if (in == null) throw new Config.ConfigException(DESCRIPTOR_SET + " missing from the jar; run the build");
            DescriptorProtos.FileDescriptorSet set = DescriptorProtos.FileDescriptorSet.parseFrom(in);

            Map<String, DescriptorProtos.FileDescriptorProto> byName = new LinkedHashMap<>();
            for (DescriptorProtos.FileDescriptorProto file : set.getFileList()) byName.put(file.getName(), file);

            Map<String, Descriptors.FileDescriptor> built = new HashMap<>();
            Map<String, Descriptors.Descriptor> out = new LinkedHashMap<>();
            for (String name : byName.keySet()) {
                for (Descriptors.Descriptor descriptor : build(name, byName, built).getMessageTypes()) {
                    collect(descriptor, out);
                }
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Descriptors.DescriptorValidationException e) {
            throw new Config.ConfigException("descriptor set is not valid: " + e.getMessage(), e);
        }
    }

    private static Descriptors.FileDescriptor build(String name, Map<String, DescriptorProtos.FileDescriptorProto> byName, Map<String, Descriptors.FileDescriptor> built) throws Descriptors.DescriptorValidationException {
        Descriptors.FileDescriptor done = built.get(name);
        if (done != null) return done;

        DescriptorProtos.FileDescriptorProto file = byName.get(name);
        if (file == null) throw new Config.ConfigException("descriptor set is missing dependency " + name);

        Descriptors.FileDescriptor[] deps = new Descriptors.FileDescriptor[file.getDependencyCount()];
        for (int i = 0; i < deps.length; i++) deps[i] = build(file.getDependency(i), byName, built);

        Descriptors.FileDescriptor fd = Descriptors.FileDescriptor.buildFrom(file, deps);
        built.put(name, fd);
        return fd;
    }

    private static void collect(Descriptors.Descriptor descriptor, Map<String, Descriptors.Descriptor> out) {
        out.put(descriptor.getFullName(), descriptor);
        for (Descriptors.Descriptor nested : descriptor.getNestedTypes()) collect(nested, out);
    }

    private static InputStream openDescriptorSet() throws IOException {
        Path external = Config.besideJar(DESCRIPTOR_SET);
        if (external != null) return Files.newInputStream(external);
        return Encoder.class.getClassLoader().getResourceAsStream(DESCRIPTOR_SET);
    }

    public static DynamicMessage append(DynamicMessage fresh, DynamicMessage previous, Map<String, Object> rule) {
        if (rule.isEmpty()) return fresh;
        Yml.allow(rule, "append", java.util.List.of("field", "key", "max"));
        return appendAt(fresh, previous, fieldPath(Yml.required(rule, "field", "append")), 0, Yml.required(rule, "key", "append"), Yml.integer(rule, "max", 0));
    }

    private static String[] fieldPath(String field) {
        if (Parser.value(field) instanceof Expr.Path path && !path.context()) {
            List<String> names = new ArrayList<>();
            names.add(path.head());
            for (Expr.Step step : path.steps()) {
                if (!(step instanceof Expr.Field f)) throw new Config.ConfigException("append: field must be a plain dotted path, got '" + field + "'");
                names.add(f.name());
            }
            return names.toArray(String[]::new);
        }
        throw new Config.ConfigException("append: field must be a plain dotted path, got '" + field + "'");
    }

    private static DynamicMessage appendAt(DynamicMessage fresh, DynamicMessage previous, String[] path, int depth, String key, int max) {
        Descriptors.FieldDescriptor f = fresh.getDescriptorForType().findFieldByName(path[depth]);
        if (f == null) {
            throw new Config.ConfigException("append: " + fresh.getDescriptorForType().getFullName() + " has no field '" + path[depth] + "'");
        }
        if (depth < path.length - 1) {
            if (!fresh.hasField(f) || !previous.hasField(f)) return fresh;
            DynamicMessage merged = appendAt((DynamicMessage) fresh.getField(f), (DynamicMessage) previous.getField(f), path, depth + 1, key, max);
            return fresh.toBuilder().setField(f, merged).build();
        }
        if (!f.isRepeated()) {
            throw new Config.ConfigException("append: '" + String.join(".", path) + "' is not a repeated field");
        }
        Descriptors.FieldDescriptor keyField = f.getMessageType().findFieldByName(key);
        if (keyField == null) {
            throw new Config.ConfigException("append: entries of '" + f.getName() + "' have no field '" + key + "'");
        }

        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < fresh.getRepeatedFieldCount(f); i++) seen.add(keyOf(fresh.getRepeatedField(f, i), keyField));

        DynamicMessage.Builder out = fresh.toBuilder();
        for (int i = 0; i < previous.getRepeatedFieldCount(f); i++) {
            Object entry = previous.getRepeatedField(f, i);
            if (!seen.add(keyOf(entry, keyField))) continue;
            if (max > 0 && out.getRepeatedFieldCount(f) >= max) break;
            out.addRepeatedField(f, entry);
        }
        return out.build();
    }

    private static String keyOf(Object entry, Descriptors.FieldDescriptor keyField) {
        return entry instanceof com.google.protobuf.Message m ? String.valueOf(m.getField(keyField)) : "";
    }

    public static DynamicMessage decode(Descriptors.Descriptor descriptor, byte[] ttm) throws IOException {
        try (com.github.luben.zstd.ZstdInputStream in = new com.github.luben.zstd.ZstdInputStream(new java.io.ByteArrayInputStream(ttm))) {
            return DynamicMessage.parseFrom(descriptor, in.readAllBytes());
        }
    }

    public static byte[] compress(byte[] serialized, int level) {
        return Zstd.compress(serialized, level);
    }
}
