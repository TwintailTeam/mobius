package app.twintaillauncher.mobius.manifest;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.config.Yml;
import app.twintaillauncher.mobius.lang.Eval;
import app.twintaillauncher.mobius.net.Provider;
import com.google.gson.JsonElement;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class Manifests {
    private static final String DISPLAY_NAME = "game_manifest.display_name | runner_manifest.display_name";

    private Manifests() { }

    public static Descriptors.Descriptor descriptor(String repository) {
        return Encoder.descriptorFor(Yml.string(Config.load().repository(repository), "message", "TwintailManifest"));
    }

    public static DynamicMessage render(Provider provider, Provider.Entry entry) {
        return new Generator(provider).render(descriptor(entry.repository()), entry);
    }

    public static DynamicMessage appendPrevious(DynamicMessage message, Provider.Entry entry, Path file, Map<String, String> flags) throws IOException {
        if (flags.containsKey("fresh") || !Files.exists(file)) return message;
        Map<String, Object> rule = Yml.map(Config.load().repository(entry.repository()), "append");
        return Encoder.append(message, Encoder.decode(message.getDescriptorForType(), Files.readAllBytes(file)), rule);
    }

    public static Path file(Path outDir, Provider.Entry entry) {
        return outDir.resolve(entry.biz() + ".ttm");
    }

    public static String displayName(DynamicMessage rendered, Provider.Entry entry, Map<String, Object> statics) {
        String declared = statics == null ? "" : Yml.string(statics, "display_name", "");
        if (!declared.isEmpty()) return declared;
        JsonElement name = Eval.first(DISPLAY_NAME, Json.of(rendered));
        if (name != null && name.isJsonPrimitive() && !name.getAsString().isEmpty()) return name.getAsString();
        String server = entry.servers().getFirst().name();
        return server.isEmpty() ? entry.biz() : server;
    }
}
