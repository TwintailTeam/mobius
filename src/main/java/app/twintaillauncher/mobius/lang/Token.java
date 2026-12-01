package app.twintaillauncher.mobius.lang;

public record Token(Kind kind, String text, int start, int end) {
    public enum Kind { WORD, STRING, OP, DOT, OPEN_BRACKET, CLOSE_BRACKET, OPEN_PAREN, CLOSE_PAREN, OPEN_BRACE, CLOSE_BRACE, COMMA, BAR, STAR, AT, SPACE, OTHER }

    public boolean is(Kind kind, String text) {
        return this.kind == kind && this.text.equals(text);
    }
}
