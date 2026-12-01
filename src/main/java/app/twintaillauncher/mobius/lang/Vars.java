package app.twintaillauncher.mobius.lang;

import app.twintaillauncher.mobius.config.Config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Vars {
    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");
    private static final int DEPTH = 8;

    private Vars() { }

    public static String expand(String text, Map<String, String> vars) {
        if (text == null || !text.contains("${")) return text;
        String out = text;
        for (int pass = 0; pass < DEPTH && out.contains("${"); pass++) {
            Matcher m = VAR.matcher(out);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String value = vars.get(m.group(1));
                if (value == null) throw new Config.ConfigException("\"" + text + "\" uses ${" + m.group(1) + "}, but no variable of that name is set here (known: " + String.join(", ", vars.keySet()) + ")");
                m.appendReplacement(sb, Matcher.quoteReplacement(value));
            }
            m.appendTail(sb);
            out = sb.toString();
        }
        return out;
    }

    public static Map<String, String> resolve(Map<String, String> vars) {
        Map<String, String> out = new LinkedHashMap<>(vars);
        for (Map.Entry<String, String> e : out.entrySet()) e.setValue(expand(e.getValue(), out));
        return out;
    }

    @SuppressWarnings("unchecked")
    public static Object deep(Object value, Map<String, String> vars) {
        return switch (value) {
            case String s -> expand(s, vars);
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) out.put(e.getKey(), deep(e.getValue(), vars));
                yield out;
            }
            case List<?> list -> {
                List<Object> out = new ArrayList<>();
                for (Object item : list) out.add(deep(item, vars));
                yield out;
            }
            case null, default -> value;
        };
    }
}
