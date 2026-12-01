package app.twintaillauncher.mobius.lang;

import com.google.gson.JsonElement;

import java.util.List;
import java.util.regex.Pattern;

public final class Expr {
    private Expr() { }

    public sealed interface Value permits Alt, Lit, Path { }

    public record Alt(List<Value> options) implements Value { }

    public record Lit(JsonElement value) implements Value { }

    public record Path(String head, boolean context, List<Step> steps) implements Value {
        public boolean endsWithAll() {
            return !steps.isEmpty() && steps.getLast() instanceof All;
        }

        public Path withoutLast() {
            return new Path(head, context, steps.subList(0, steps.size() - 1));
        }
    }

    public sealed interface Step permits Field, Index, All, Filter { }

    public record Field(String name) implements Step { }

    public record Index(int index) implements Step { }

    public record All() implements Step { }

    public record Filter(List<Test> tests) implements Step { }

    public record Test(String field, String op, Template value) { }

    public record Template(List<Object> parts) { }

    public sealed interface Cond permits Any, Every, Not, Exists, Compare, Matches { }

    public record Any(List<Cond> options) implements Cond { }

    public record Every(List<Cond> parts) implements Cond { }

    public record Not(Cond inner) implements Cond { }

    public record Exists(Value value, boolean present) implements Cond { }

    public record Compare(Value value, boolean equal, String literal) implements Cond { }

    public record Matches(Value value, Pattern pattern) implements Cond { }
}
