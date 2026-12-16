package app.twintaillauncher.mobius.lang

import app.twintaillauncher.mobius.config.Config
import com.google.gson.JsonPrimitive
import net.shadowmaster435.parsinator.Parsinator
import net.shadowmaster435.parsinator.dsl.ParsinatorBuilder
import net.shadowmaster435.parsinator.dsl.ParsinatorHolder
import net.shadowmaster435.parsinator.parser.AbstractParsinatorParser
import net.shadowmaster435.parsinator.exception.ParsinatorParseException
import net.shadowmaster435.parsinator.util.ParsinatorDebugFlags
import net.shadowmaster435.parsinator.util.ParsinatorErrorType
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

object Parser {
    private val values = ConcurrentHashMap<String, Expr.Value>()
    private val conditions = ConcurrentHashMap<String, Expr.Cond>()
    private val templates = ConcurrentHashMap<String, Expr.Template>()

    @JvmStatic
    fun value(text: String): Expr.Value = values[text] ?: Grammar(text).value().also { values[text] = it }

    @JvmStatic
    fun condition(text: String): Expr.Cond = conditions[text] ?: Grammar(text).condition().also { conditions[text] = it }

    @JvmStatic
    fun template(text: String): Expr.Template = templates[text] ?: Grammar(text).template().also { templates[text] = it }

    @JvmStatic
    fun expand(text: String?, vars: Map<String, String>): String? {
        if (text == null || !text.contains("\${")) return text
        var out: String = text
        var pass = 0
        while (pass < VARIABLE_DEPTH && out.contains("\${")) {
            val sb = StringBuilder()
            for (piece in pieces[out] ?: Grammar(out).variables().also { pieces[out] = it }) {
                if (piece is Reference) {
                    sb.append(vars[piece.name] ?: throw Config.ConfigException("\"$text\" uses \${${piece.name}}, but no variable of that name is set here (known: ${vars.keys.joinToString(", ")})"))
                } else {
                    sb.append(piece as String)
                }
            }
            out = sb.toString()
            pass++
        }
        return out
    }

    @JvmStatic
    fun substitute(text: String, replace: (String) -> String): String {
        if (!text.contains("\${")) return text
        val pieces = pieces[text] ?: Grammar(text).variables().also { pieces[text] = it }
        return pieces.joinToString("") { if (it is Reference) replace(it.name) else it as String }
    }

    @JvmStatic
    fun resolve(vars: Map<String, String>): MutableMap<String, String> {
        val out = LinkedHashMap(vars)
        for (e in out.entries) e.setValue(expand(e.value, out)!!)
        return out
    }

    @JvmStatic
    fun deep(value: Any?, vars: Map<String, String>): Any? = when (value) {
        is String -> expand(value, vars)
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in value) out[k as String] = deep(v, vars)
            out
        }
        is List<*> -> value.map { deep(it, vars) }.toMutableList()
        else -> value
    }

    @JvmStatic
    fun arguments(help: String, args: Array<String>): Arguments {
        val options = Grammar(help + "\n").options()
        val positional = mutableListOf<String>()
        val flags = LinkedHashMap<String, String>()
        if (args.isEmpty()) return Arguments(positional, flags)
        for (arg in Grammar(args.joinToString(SEPARATOR, postfix = SEPARATOR)).arguments(options)) {
            if (arg is Flag) flags[arg.name] = arg.value else positional.add(arg as String)
        }
        return Arguments(positional, flags)
    }

    @JvmStatic
    fun version(text: String): Version = Version(text, Grammar(text).version())

    @JvmStatic
    fun list(text: String): List<String> = Grammar(text).list()

    private const val VARIABLE_DEPTH = 8
    internal const val SEPARATOR = "\u0000"
    private val pieces = ConcurrentHashMap<String, List<Any>>()
}

class Arguments(@get:JvmName("positional") val positional: List<String>, @get:JvmName("flags") val flags: MutableMap<String, String>)

class Version(private val text: String, private val parts: List<String>) : Comparable<Version> {
    fun numbers(): IntArray? = try {
        IntArray(parts.size) { Integer.parseInt(parts[it].trim()) }
    } catch (_: NumberFormatException) {
        null
    }

    override fun compareTo(other: Version): Int {
        for (i in 0 until maxOf(parts.size, other.parts.size)) {
            val one = if (i < parts.size) parts[i].trim() else "0"
            val two = if (i < other.parts.size) other.parts[i].trim() else "0"
            val result = if (one.matches(DIGITS) && two.matches(DIGITS)) Integer.compare(Integer.parseInt(one), Integer.parseInt(two)) else one.compareTo(two)
            if (result != 0) return result
        }
        return 0
    }

    fun atLeast(floor: Version): Boolean {
        if (floor.text.isEmpty()) return true
        for (i in 0 until maxOf(parts.size, floor.parts.size)) {
            val left = if (i < parts.size) orZero(parts[i]) else 0
            val right = if (i < floor.parts.size) orZero(floor.parts[i]) else 0
            if (left != right) return left > right
        }
        return true
    }

    override fun toString() = text

    private companion object {
        val DIGITS = Regex("\\d+")

        fun orZero(part: String): Int = try {
            Integer.parseInt(part.trim())
        } catch (_: NumberFormatException) {
            0
        }
    }
}

internal class Flag(val name: String, val value: String)

internal class Reference(val name: String)

internal class Grammar(private val text: String) {
    private class Result(val value: Any?, val end: Int)
    private class Head(val name: String, val context: Boolean)
    private class Tail(val kind: String, val literal: String = "", val op: String = "")

    fun value(): Expr.Value = whole {
        chain(false) {
            ws()
            alternatives()
            ws()
        } makes { (it as List<*>)[0] }
    } as Expr.Value

    fun condition(): Expr.Cond = whole {
        chain(false) {
            any()
            ws()
        } makes { (it as List<*>)[0] }
    } as Expr.Cond

    fun template(): Expr.Template {
        val pieces = parse {
            repeating(false, true) {
                branch(false) {
                    token(false, "{{", false) makes { "{" }
                    token(false, "}}", false) makes { "}" }
                    manual(false) { p ->
                        if (p.char != '{') return@manual ParsinatorErrorType.CHAIN_FAIL
                        val open = p.index
                        var depth = 1
                        var j = open + 1
                        while (j < text.length && depth > 0) {
                            if (text[j] == '{') depth++
                            if (text[j] == '}') depth--
                            j++
                        }
                        if (depth > 0) throw Config.ConfigException("template \"$text\": the { at column ${open + 1} is never closed")
                        held = Parser.value(text.substring(open + 1, j - 1).trim())
                        p.inc(j - open)
                        null
                    }
                    manual(false) { p ->
                        if (p.char == '}') throw Config.ConfigException("template \"$text\": stray } at column ${p.index + 1}, write }} for a literal one")
                        ParsinatorErrorType.CHAIN_FAIL
                    }
                    manual(false) { p ->
                        if (p.eof) return@manual ParsinatorErrorType.EOF
                        val start = p.index
                        while (!p.eof && p.char != '{' && p.char != '}') p.inc()
                        held = text.substring(start, p.index)
                        null
                    }
                }
            }
        }
        val parts = mutableListOf<Any>()
        for (part in pieces as List<*>) {
            if (part is String && parts.lastOrNull() is String) parts[parts.size - 1] = parts.last() as String + part else parts.add(part!!)
        }
        return Expr.Template(parts.toList())
    }

    fun variables(): List<Any> = (parse {
        repeating(false, true) {
            branch(false) {
                chain(false) {
                    symbol("\${")
                    name(false, VARIABLE, canBeEmpty = false)
                    symbol("}")
                } makes { Reference((it as List<*>)[0] as String) }
                manual(false) { p ->
                    if (p.eof) return@manual ParsinatorErrorType.EOF
                    val start = p.index
                    p.inc()
                    while (!p.eof && p.char != '$') p.inc()
                    held = text.substring(start, p.index)
                    null
                }
            }
        }
    } as List<*>).map { it!! }

    fun options(): Map<String, Boolean> = (parse {
        repeating(false, true) {
            branch(false) {
                chain(false) {
                    indent()
                    symbol("--")
                    name(false, OPTION, canBeEmpty = false)
                    symbol(" ")
                    manual(false, excludeFromChains = true) { p -> if (p.eof || p.char == ' ' || p.char == '\n') ParsinatorErrorType.CHAIN_FAIL else null }
                    until("\n")
                    symbol("\n")
                } makes { ((it as List<*>)[0] as String) to true }
                chain(false) {
                    indent()
                    symbol("--")
                    name(false, OPTION, canBeEmpty = false)
                    until("\n")
                    symbol("\n")
                } makes { ((it as List<*>)[0] as String) to false }
                chain(false) {
                    until("\n")
                    symbol("\n")
                } makes { "" }
            }
        }
    } as List<*>).filterIsInstance<Pair<*, *>>().associate { it.first as String to it.second as Boolean }

    fun arguments(options: Map<String, Boolean>): List<Any> = (parse {
        repeating(false, true) {
            branch(false) {
                chain(false) {
                    symbol("--")
                    known(options, null)
                    symbol("=")
                    until(Parser.SEPARATOR)
                    symbol(Parser.SEPARATOR)
                } makes { flagOf(it) }
                chain(false) {
                    symbol("--")
                    known(options, true)
                    symbol(Parser.SEPARATOR)
                    manual(false, excludeFromChains = true) { p -> if (p.eof || p.string.startsWith("--", p.index)) ParsinatorErrorType.CHAIN_FAIL else null }
                    until(Parser.SEPARATOR)
                    symbol(Parser.SEPARATOR)
                } makes { flagOf(it) }
                chain(false) {
                    symbol("--")
                    known(options, true)
                    symbol(Parser.SEPARATOR)
                } makes { throw Config.ConfigException("--${(it as List<*>)[0]} needs a value") }
                chain(false) {
                    symbol("--")
                    known(options, false)
                    symbol(Parser.SEPARATOR)
                } makes { Flag((it as List<*>)[0] as String, "true") }
                chain(false) {
                    symbol("--")
                    until(Parser.SEPARATOR)
                } makes { throw Config.ConfigException("unknown option --${(it as List<*>)[0]}, see help") }
                chain(false) {
                    manual(false, excludeFromChains = true) { p -> if (p.string.startsWith("--", p.index)) ParsinatorErrorType.CHAIN_FAIL else null }
                    until(Parser.SEPARATOR)
                    symbol(Parser.SEPARATOR)
                } makes { (it as List<*>)[0] }
            }
        }
    } as List<*>).map { it!! }

    fun version(): List<String> {
        val parts = (parse {
            chain(false) {
                until(".")
                repeating(false, true) {
                    symbol(".")
                    until(".")
                }
            } makes {
                val list = it as List<*>
                listOf(list[0]) + list[1] as List<*>
            }
        } as List<*>).map { it as String }.toMutableList()
        if (text.isEmpty()) return parts
        while (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeLast()
        return parts
    }

    fun list(): List<String> = (parse {
        repeating(false, true) {
            branch(false) {
                manual(false) { p ->
                    if (p.eof || !LIST_SEPARATOR.matches(p.char.toString())) return@manual ParsinatorErrorType.CHAIN_FAIL
                    while (!p.eof && LIST_SEPARATOR.matches(p.char.toString())) p.inc()
                    null
                }
                manual(false) { p ->
                    val start = p.index
                    while (!p.eof && !LIST_SEPARATOR.matches(p.char.toString())) p.inc()
                    if (p.index == start) return@manual ParsinatorErrorType.CHAIN_FAIL
                    held = text.substring(start, p.index)
                    null
                }
            }
        }
    } as List<*>).filterIsInstance<String>()

    private fun ParsinatorBuilder.alternatives() = chain(false) {
        operand()
        repeating(false, true) {
            ws()
            symbol("|")
            ws()
            operand()
        }
    } makes {
        val list = it as List<*>
        val rest = (list[1] as List<*>).map { v -> v as Expr.Value }
        if (rest.isEmpty()) list[0] else Expr.Alt(listOf(list[0] as Expr.Value) + rest)
    }

    private fun ParsinatorBuilder.operand() = branch(false) {
        string() makes { Expr.Lit(JsonPrimitive(it as String)) }
        word(INTEGER) makes { Expr.Lit(JsonPrimitive((it as String).toLong())) }
        word(BOOLEAN) makes { Expr.Lit(JsonPrimitive((it as String).toBoolean())) }
        path()
        fail { pos -> found(pos)?.let { "expected a value, found '$it'" } ?: "expected a value" }
    }

    private fun ParsinatorBuilder.path() = chain(false) {
        branch(false) {
            chain(false) {
                symbol("@")
                branch(false) {
                    name()
                    expect("a name")
                }
            } makes { Head((it as List<*>)[0] as String, true) }
            name() makes { Head(it as String, false) }
        }
        repeating(false, true) {
            branch(false) {
                field()
                bracket()
            }
        }
    } makes {
        val list = it as List<*>
        val head = list[0] as Head
        Expr.Path(head.name, head.context, (list[1] as List<*>).map { s -> s as Expr.Step })
    }

    private fun ParsinatorBuilder.field() = chain(false) {
        symbol(".")
        branch(false) {
            name()
            expect("a field name after '.'")
        }
    } makes { Expr.Field((it as List<*>)[0] as String) }

    private fun ParsinatorBuilder.bracket() = chain(false) {
        symbol("[")
        ws()
        branch(false) {
            chain(false) {
                symbol("*")
                ws()
                branch(false) {
                    symbol("]")
                    expect("']'")
                }
            } makes { Expr.All }
            chain(false) {
                word(DIGITS)
                ws()
                symbol("]")
            } makes { Expr.Index(((it as List<*>)[0] as String).toInt()) }
            chain(false) {
                test()
                repeating(false, true) {
                    symbol(",")
                    test()
                }
                symbol("]")
            } makes {
                val list = it as List<*>
                Expr.Filter(listOf(list[0] as Expr.Test) + (list[1] as List<*>).map { t -> t as Expr.Test })
            }
        }
    } makes { (it as List<*>)[0] }

    private fun ParsinatorBuilder.test() = chain(false) {
        ws()
        branch(false) {
            name()
            expect("a field name to filter on")
        }
        filterOperator()
        filterValue()
    } makes {
        val list = it as List<*>
        Expr.Test(list[0] as String, list[1] as String, list[2] as Expr.Template)
    }

    private fun ParsinatorBuilder.any(): AbstractParsinatorParser = chain(false) {
        every()
        repeating(false, true) {
            ws()
            keyword("or", true)
            every()
        }
    } makes {
        val list = it as List<*>
        val rest = (list[1] as List<*>).map { c -> c as Expr.Cond }
        if (rest.isEmpty()) list[0] else Expr.Any(listOf(list[0] as Expr.Cond) + rest)
    }

    private fun ParsinatorBuilder.every() = chain(false) {
        unary()
        repeating(false, true) {
            ws()
            keyword("and", true)
            unary()
        }
    } makes {
        val list = it as List<*>
        val rest = (list[1] as List<*>).map { c -> c as Expr.Cond }
        if (rest.isEmpty()) list[0] else Expr.Every(listOf(list[0] as Expr.Cond) + rest)
    }

    private fun ParsinatorBuilder.unary(): ParsinatorHolder = branch(false) {
        chain(false) {
            ws()
            keyword("not", true)
            sub { unary() }
        } makes { Expr.Not((it as List<*>)[0] as Expr.Cond) }
        chain(false) {
            ws()
            symbol("(")
            sub { any() }
            ws()
            branch(false) {
                symbol(")")
                expect("')'")
            }
        } makes { (it as List<*>)[0] }
        comparison()
    }

    private fun ParsinatorBuilder.comparison() = chain(false) {
        ws()
        alternatives()
        ws()
        branch(false) {
            keyword("exists") makes { Tail("exists") }
            keyword("missing") makes { Tail("missing") }
            chain(false) {
                branch(false) {
                    token(false, "==", false)
                    token(false, "!=", false)
                }
                literal()
            } makes {
                val list = it as List<*>
                Tail("compare", list[1] as String, list[0] as String)
            }
            chain(false) {
                keyword("matches", true)
                literal()
            } makes { Tail("matches", (it as List<*>)[0] as String) }
            fail { pos -> found(pos)?.let { "expected exists, missing, ==, != or matches, found '$it'" } ?: "expected exists, missing, ==, != or matches" }
        }
    } makes {
        val list = it as List<*>
        val value = list[0] as Expr.Value
        val tail = list[1] as Tail
        when (tail.kind) {
            "exists" -> Expr.Exists(value, true)
            "missing" -> Expr.Exists(value, false)
            "compare" -> Expr.Compare(value, tail.op == "==", tail.literal)
            else -> matchesOf(value, tail.literal, indexRange.first)
        }
    }

    private fun ParsinatorBuilder.literal() = chain(false) {
        ws()
        branch(false) {
            string()
            name()
            fail { "expected a value to compare with" }
        }
    } makes { (it as List<*>)[0] }

    private fun ParsinatorBuilder.indent() = manual(false, excludeFromChains = true) { p ->
        if (p.char != ' ') return@manual ParsinatorErrorType.CHAIN_FAIL
        while (p.char == ' ') p.inc()
        null
    }

    private fun ParsinatorBuilder.known(options: Map<String, Boolean>, value: Boolean?) = manual(false) { p ->
        val start = p.index
        while (!p.eof && p.char != '=' && !p.string.startsWith(Parser.SEPARATOR, p.index)) p.inc()
        val name = p.string.substring(start, p.index)
        val takes = options[name]
        if (takes == null || (value != null && takes != value)) {
            p.dec(p.index - start)
            return@manual ParsinatorErrorType.CHAIN_FAIL
        }
        held = name
        null
    }

    private fun ParsinatorBuilder.until(vararg stops: String) = manual(false) { p ->
        val start = p.index
        while (!p.eof && stops.none { p.string.startsWith(it, p.index) }) p.inc()
        if (stops.size > 1 && (p.eof || !p.string.startsWith(stops[0], p.index))) return@manual ParsinatorErrorType.CHAIN_FAIL
        held = p.string.substring(start, p.index)
        null
    }

    private fun ParsinatorBuilder.sub(rule: ParsinatorBuilder.() -> Unit) = manual(false) { p ->
        val r = run(p.index, rule) ?: return@manual ParsinatorErrorType.CHAIN_FAIL
        held = r.value
        p.inc(r.end - p.index)
        null
    }

    private fun ParsinatorBuilder.ws() = manual(false, excludeFromChains = true) { p ->
        while (!p.eof && SPACE.matches(p.char.toString())) p.inc()
        null
    }

    private fun ParsinatorBuilder.symbol(s: String) = token(false, s, false, true)

    private fun ParsinatorBuilder.name() = name(false, WORD, canBeEmpty = false)

    private fun ParsinatorBuilder.word(shape: Regex) = manual(false) { p ->
        val w = wordAt(p.string, p.index)
        if (w == null || !w.matches(shape)) return@manual ParsinatorErrorType.CHAIN_FAIL
        held = w
        p.inc(w.length)
        null
    }

    private fun ParsinatorBuilder.keyword(w: String, exclude: Boolean = false) = manual(false, excludeFromChains = exclude) { p ->
        if (wordAt(p.string, p.index) != w) return@manual ParsinatorErrorType.CHAIN_FAIL
        held = w
        p.inc(w.length)
        null
    }

    private fun ParsinatorBuilder.string() = manual(false) { p ->
        val quote = p.char
        if (quote != '\'' && quote != '"') return@manual ParsinatorErrorType.CHAIN_FAIL
        held = readString(p.index)
        p.inc(stringEnd(p.index) - p.index)
        null
    }

    private fun ParsinatorBuilder.filterOperator() = manual(false) { p ->
        val pos = p.index
        val op = OPERATORS.firstOrNull { text.startsWith(it, pos) }
            ?: throw error(pos, found(pos)?.let { "expected a filter operator (= != ~= !~= ^= !^=), found '$it'" } ?: "expected a filter operator (= != ~= !~= ^= !^=) at the end")
        if (op !in FILTER_OPERATORS) throw error(pos, "'$op' is not a filter operator, use = != ~= !~= ^= or !^=")
        held = op
        p.inc(op.length)
        null
    }

    private fun ParsinatorBuilder.filterValue() = manual(false) { p ->
        val start = p.index
        var i = start
        var depth = 0
        while (true) {
            if (i >= text.length) throw error(i, "the [ is never closed")
            val c = text[i]
            if (c == '\'' || c == '"') {
                i = stringEnd(i)
                continue
            }
            if (c == '{') depth++
            if (c == '}') depth--
            if (depth == 0 && (c == ',' || c == ']')) break
            i++
        }
        held = Parser.template(text.substring(start, i).trim())
        p.inc(i - start)
        null
    }

    private fun ParsinatorBuilder.expect(what: String) = fail { pos -> found(pos)?.let { "expected $what, found '$it'" } ?: "expected $what at the end" }

    private fun ParsinatorBuilder.fail(message: (Int) -> String) = manual(false) { p -> throw error(p.index, message(p.index)) }

    private fun flagOf(parsed: Any?): Flag {
        val list = parsed as List<*>
        return Flag(list[0] as String, list[1] as String)
    }

    private fun matchesOf(value: Expr.Value, regex: String, pos: Int): Expr.Matches = try {
        Expr.Matches(value, Pattern.compile(regex))
    } catch (e: PatternSyntaxException) {
        throw error(pos, "bad regex '$regex': ${e.description}")
    }

    private fun whole(rule: ParsinatorBuilder.() -> Unit): Any? {
        val r = run(0, rule)!!
        if (r.end < text.length) throw error(r.end, "unexpected '${found(r.end)}'")
        return r.value
    }

    private fun parse(rule: ParsinatorBuilder.() -> Unit): Any? = run(0, rule)!!.value

    private fun run(start: Int, rule: ParsinatorBuilder.() -> Unit): Result? {
        val parser = Parsinator(FLAGS) {
            chain(false) {
                manual(false, excludeFromChains = true) { p ->
                    p.goto(start)
                    null
                }
                rule()
            } makes { (it as List<*>)[0] }
        }
        return try {
            val value = parser.parse<Any?>(text)
            Result(value, parser.index)
        } catch (_: ParsinatorParseException) {
            null
        }
    }

    private fun readString(open: Int): String {
        val quote = text[open]
        val out = StringBuilder()
        var i = open + 1
        while (i < text.length && text[i] != quote) {
            if (text[i] == '\\' && i + 1 < text.length) i++
            out.append(text[i])
            i++
        }
        if (i >= text.length) throw Config.ConfigException("expression \"$text\": the string opened at column ${open + 1} is never closed")
        return out.toString()
    }

    private fun stringEnd(open: Int): Int {
        val quote = text[open]
        var i = open + 1
        while (i < text.length && text[i] != quote) {
            if (text[i] == '\\' && i + 1 < text.length) i++
            i++
        }
        if (i >= text.length) throw Config.ConfigException("expression \"$text\": the string opened at column ${open + 1} is never closed")
        return i + 1
    }

    private fun found(pos: Int): String? {
        if (pos >= text.length) return null
        val c = text[pos]
        if (c == '\'' || c == '"') return readString(pos)
        OPERATORS.firstOrNull { text.startsWith(it, pos) }?.let { return it }
        wordAt(text, pos)?.let { return it }
        if (SPACE.matches(c.toString())) {
            var i = pos
            while (i < text.length && SPACE.matches(text[i].toString())) i++
            return text.substring(pos, i)
        }
        return c.toString()
    }

    private fun error(pos: Int, message: String) = Config.ConfigException("expression \"$text\": $message (column ${pos + 1})")

    companion object {
        private val FLAGS = ParsinatorDebugFlags(parserHardThrow = true)
        private val WORD = Regex("[A-Za-z0-9_\\-]")
        private val VARIABLE = Regex("[A-Za-z0-9_]")
        private val OPTION = Regex("[a-z0-9-]")
        private val LIST_SEPARATOR = Regex("[,\\s]")
        private val SPACE = Regex("\\s")
        private val INTEGER = Regex("-?\\d+")
        private val BOOLEAN = Regex("true|false")
        private val DIGITS = Regex("\\d+")
        private val OPERATORS = listOf("!~=", "!^=", "==", "!=", "~=", "^=", "=")
        private val FILTER_OPERATORS = setOf("=", "!=", "~=", "!~=", "^=", "!^=")

        internal fun wordAt(s: String, start: Int): String? {
            var i = start
            while (i < s.length && WORD.matches(s[i].toString())) i++
            return if (i == start) null else s.substring(start, i)
        }
    }
}
