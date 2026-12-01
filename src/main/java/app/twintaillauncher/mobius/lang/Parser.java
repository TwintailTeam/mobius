package app.twintaillauncher.mobius.lang;

import app.twintaillauncher.mobius.config.Config;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public final class Parser {
    private static final Set<String> FILTER_OPS = Set.of("=", "!=", "~=", "!~=", "^=", "!^=");
    private static final Map<String, Expr.Value> VALUES = new ConcurrentHashMap<>();
    private static final Map<String, Expr.Cond> CONDITIONS = new ConcurrentHashMap<>();
    private static final Map<String, Expr.Template> TEMPLATES = new ConcurrentHashMap<>();

    private final String text;
    private final List<Token> tokens;
    private int at;

    private Parser(String text) {
        this.text = text;
        this.tokens = Lexer.tokens(text);
    }

    public static Expr.Value value(String text) {
        Expr.Value cached = VALUES.get(text);
        if (cached != null) return cached;
        Parser p = new Parser(text);
        p.space();
        Expr.Value parsed = p.alternatives();
        p.end();
        VALUES.put(text, parsed);
        return parsed;
    }

    public static Expr.Cond condition(String text) {
        Expr.Cond cached = CONDITIONS.get(text);
        if (cached != null) return cached;
        Parser p = new Parser(text);
        Expr.Cond parsed = p.any();
        p.end();
        CONDITIONS.put(text, parsed);
        return parsed;
    }

    public static Expr.Template template(String text) {
        Expr.Template cached = TEMPLATES.get(text);
        if (cached != null) return cached;
        List<Object> parts = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{' && i + 1 < text.length() && text.charAt(i + 1) == '{') {
                plain.append('{');
                i++;
            } else if (c == '}' && i + 1 < text.length() && text.charAt(i + 1) == '}') {
                plain.append('}');
                i++;
            } else if (c == '{') {
                int depth = 1;
                int j = i + 1;
                while (j < text.length() && depth > 0) {
                    if (text.charAt(j) == '{') depth++;
                    if (text.charAt(j) == '}') depth--;
                    j++;
                }
                if (depth > 0) throw new Config.ConfigException("template \"" + text + "\": the { at column " + (i + 1) + " is never closed");
                if (!plain.isEmpty()) parts.add(plain.toString());
                plain.setLength(0);
                parts.add(value(text.substring(i + 1, j - 1).trim()));
                i = j - 1;
            } else if (c == '}') {
                throw new Config.ConfigException("template \"" + text + "\": stray } at column " + (i + 1) + ", write }} for a literal one");
            } else {
                plain.append(c);
            }
        }
        if (!plain.isEmpty()) parts.add(plain.toString());
        Expr.Template parsed = new Expr.Template(List.copyOf(parts));
        TEMPLATES.put(text, parsed);
        return parsed;
    }

    private Expr.Value alternatives() {
        List<Expr.Value> options = new ArrayList<>();
        options.add(operand());
        while (true) {
            int mark = at;
            space();
            if (!peekIs(Token.Kind.BAR)) {
                at = mark;
                break;
            }
            at++;
            space();
            options.add(operand());
        }
        return options.size() == 1 ? options.getFirst() : new Expr.Alt(List.copyOf(options));
    }

    private Expr.Value operand() {
        Token t = peek();
        if (t == null) fail("expected a value");
        if (t.kind() == Token.Kind.STRING) {
            at++;
            return new Expr.Lit(new JsonPrimitive(t.text()));
        }
        if (t.kind() == Token.Kind.WORD && t.text().matches("-?\\d+")) {
            at++;
            return new Expr.Lit(new JsonPrimitive(Long.parseLong(t.text())));
        }
        if (t.kind() == Token.Kind.WORD && (t.text().equals("true") || t.text().equals("false"))) {
            at++;
            return new Expr.Lit(new JsonPrimitive(Boolean.parseBoolean(t.text())));
        }
        if (t.kind() == Token.Kind.AT || t.kind() == Token.Kind.WORD) return path();
        fail("expected a value, found '" + t.text() + "'");
        return null;
    }

    private Expr.Path path() {
        boolean context = false;
        if (peekIs(Token.Kind.AT)) {
            at++;
            context = true;
        }
        String head = expect(Token.Kind.WORD, "a name").text();
        List<Expr.Step> steps = new ArrayList<>();
        while (true) {
            if (peekIs(Token.Kind.DOT)) {
                at++;
                steps.add(new Expr.Field(expect(Token.Kind.WORD, "a field name after '.'").text()));
            } else if (peekIs(Token.Kind.OPEN_BRACKET)) {
                at++;
                steps.add(bracket());
            } else {
                break;
            }
        }
        return new Expr.Path(head, context, List.copyOf(steps));
    }

    private Expr.Step bracket() {
        space();
        if (peekIs(Token.Kind.STAR)) {
            at++;
            space();
            expect(Token.Kind.CLOSE_BRACKET, "']'");
            return new Expr.All();
        }
        Token t = peek();
        if (t != null && t.kind() == Token.Kind.WORD && t.text().matches("\\d+")) {
            int mark = at;
            at++;
            space();
            if (peekIs(Token.Kind.CLOSE_BRACKET)) {
                at++;
                return new Expr.Index(Integer.parseInt(t.text()));
            }
            at = mark;
        }
        List<Expr.Test> tests = new ArrayList<>();
        while (true) {
            space();
            String field = expect(Token.Kind.WORD, "a field name to filter on").text();
            Token op = expect(Token.Kind.OP, "a filter operator (= != ~= !~= ^= !^=)");
            if (!FILTER_OPS.contains(op.text())) fail("'" + op.text() + "' is not a filter operator, use = != ~= !~= ^= or !^=");
            int start = op.end();
            int depth = 0;
            while (true) {
                Token v = peek();
                if (v == null) fail("the [ is never closed");
                if (v.kind() == Token.Kind.OPEN_BRACE) depth++;
                if (v.kind() == Token.Kind.CLOSE_BRACE) depth--;
                if (depth == 0 && (v.kind() == Token.Kind.COMMA || v.kind() == Token.Kind.CLOSE_BRACKET)) break;
                at++;
            }
            Token peek = peek();
            assert peek != null;
            tests.add(new Expr.Test(field, op.text(), template(text.substring(start, peek.start()).trim())));
            if (peekIs(Token.Kind.COMMA)) {
                at++;
                continue;
            }
            at++;
            return new Expr.Filter(List.copyOf(tests));
        }
    }

    private Expr.Cond any() {
        List<Expr.Cond> options = new ArrayList<>();
        options.add(every());
        while (word("or")) options.add(every());
        return options.size() == 1 ? options.getFirst() : new Expr.Any(List.copyOf(options));
    }

    private Expr.Cond every() {
        List<Expr.Cond> parts = new ArrayList<>();
        parts.add(unary());
        while (word("and")) parts.add(unary());
        return parts.size() == 1 ? parts.getFirst() : new Expr.Every(List.copyOf(parts));
    }

    private Expr.Cond unary() {
        if (word("not")) return new Expr.Not(unary());
        space();
        if (peekIs(Token.Kind.OPEN_PAREN)) {
            at++;
            Expr.Cond inner = any();
            space();
            expect(Token.Kind.CLOSE_PAREN, "')'");
            return inner;
        }
        return test();
    }

    private Expr.Cond test() {
        space();
        Expr.Value value = alternatives();
        space();
        Token t = peek();
        if (t == null) fail("expected exists, missing, ==, != or matches");
        if (t.is(Token.Kind.WORD, "exists")) {
            at++;
            return new Expr.Exists(value, true);
        }
        if (t.is(Token.Kind.WORD, "missing")) {
            at++;
            return new Expr.Exists(value, false);
        }
        if (t.is(Token.Kind.OP, "==") || t.is(Token.Kind.OP, "!=")) {
            at++;
            return new Expr.Compare(value, t.text().equals("=="), literal());
        }
        if (t.is(Token.Kind.WORD, "matches")) {
            at++;
            String regex = literal();
            try {
                return new Expr.Matches(value, Pattern.compile(regex));
            } catch (PatternSyntaxException e) {
                fail("bad regex '" + regex + "': " + e.getDescription());
            }
        }
        fail("expected exists, missing, ==, != or matches, found '" + t.text() + "'");
        return null;
    }

    private String literal() {
        space();
        Token t = peek();
        if (t == null || (t.kind() != Token.Kind.STRING && t.kind() != Token.Kind.WORD)) fail("expected a value to compare with");
        at++;
        return t.text();
    }

    private boolean word(String word) {
        int mark = at;
        space();
        Token t = peek();
        if (t != null && t.is(Token.Kind.WORD, word)) {
            at++;
            return true;
        }
        at = mark;
        return false;
    }

    private void space() {
        while (at < tokens.size() && tokens.get(at).kind() == Token.Kind.SPACE) at++;
    }

    private void end() {
        space();
        if (at < tokens.size()) fail("unexpected '" + tokens.get(at).text() + "'");
    }

    private Token peek() {
        return at < tokens.size() ? tokens.get(at) : null;
    }

    private boolean peekIs(Token.Kind kind) {
        Token t = peek();
        return t != null && t.kind() == kind;
    }

    private Token expect(Token.Kind kind, String what) {
        Token t = peek();
        if (t == null || t.kind() != kind) fail("expected " + what + (t == null ? " at the end" : ", found '" + t.text() + "'"));
        at++;
        return t;
    }

    private void fail(String message) {
        int column = at < tokens.size() ? tokens.get(at).start() + 1 : text.length() + 1;
        throw new Config.ConfigException("expression \"" + text + "\": " + message + " (column " + column + ")");
    }
}
