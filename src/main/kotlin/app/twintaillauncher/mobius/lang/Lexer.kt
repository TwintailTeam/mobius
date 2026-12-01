package app.twintaillauncher.mobius.lang

import app.twintaillauncher.mobius.config.Config
import net.shadowmaster435.parsinator.Parsinator
import net.shadowmaster435.parsinator.util.ParsinatorDebugFlags
import net.shadowmaster435.parsinator.util.ParsinatorErrorType

object Lexer {
    private val OPERATORS = listOf("!~=", "!^=", "==", "!=", "~=", "^=", "=")
    private val SYMBOLS = linkedMapOf(
        "." to Token.Kind.DOT,
        "[" to Token.Kind.OPEN_BRACKET,
        "]" to Token.Kind.CLOSE_BRACKET,
        "(" to Token.Kind.OPEN_PAREN,
        ")" to Token.Kind.CLOSE_PAREN,
        "{" to Token.Kind.OPEN_BRACE,
        "}" to Token.Kind.CLOSE_BRACE,
        "," to Token.Kind.COMMA,
        "|" to Token.Kind.BAR,
        "*" to Token.Kind.STAR,
        "@" to Token.Kind.AT,
    )

    @JvmStatic
    fun tokens(text: String): List<Token> {
        val lexer = Parsinator(ParsinatorDebugFlags(parserHardThrow = true)) {
            repeating(false, true) {
                branch(false) {
                    for (op in OPERATORS) {
                        token(false, op, false) makes { Token(Token.Kind.OP, op, indexRange.first, indexRange.last) }
                    }
                    for ((symbol, kind) in SYMBOLS) {
                        token(false, symbol, false) makes { Token(kind, symbol, indexRange.first, indexRange.last) }
                    }
                    name(false, Regex("[A-Za-z0-9_\\-]"), canBeEmpty = false) makes { Token(Token.Kind.WORD, it as String, indexRange.first, indexRange.last) }
                    name(false, Regex("\\s"), canBeEmpty = false) makes { Token(Token.Kind.SPACE, it as String, indexRange.first, indexRange.last) }
                    manual(false) { p ->
                        val quote = p.char
                        if (quote != '\'' && quote != '"') return@manual ParsinatorErrorType.CHAIN_FAIL
                        val start = p.index
                        val out = StringBuilder()
                        p.inc()
                        while (!p.eof && p.char != quote) {
                            if (p.char == '\\' && p.inbounds(1)) p.inc()
                            out.append(p.char)
                            p.inc()
                        }
                        if (p.eof) throw Config.ConfigException("expression \"$text\": the string opened at column ${start + 1} is never closed")
                        p.inc()
                        held = out.toString()
                        null
                    } makes { Token(Token.Kind.STRING, it as String, indexRange.first, indexRange.last) }
                    manual(false) { p ->
                        if (p.eof) return@manual ParsinatorErrorType.EOF
                        held = p.char.toString()
                        p.inc()
                        null
                    } makes { Token(Token.Kind.OTHER, it as String, indexRange.first, indexRange.last) }
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        val tokens = (lexer.parse(text) as List<Any?>).map { it as Token }
        val end = tokens.lastOrNull()?.end ?: 0
        if (end != text.length) throw Config.ConfigException("expression \"$text\": cannot read past column ${end + 1}")
        return tokens
    }
}
