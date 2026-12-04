package app.twintaillauncher.mobius.lang

import app.twintaillauncher.mobius.config.Config
import com.google.gson.JsonPrimitive
import net.shadowmaster435.parsinator.Parsinator
import net.shadowmaster435.parsinator.dsl.ParsinatorBuilder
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
    } catch (e: NumberFormatException) {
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
        } catch (e: NumberFormatException) {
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

    fun value(): Expr.Value {
        val r = run(0) {
            chain(false) {
                ws()
                call(0, ::alternatives)
                ws()
            } makes { (it as List<*>)[0] }
        }!!
        end(r.end)
        return r.value as Expr.Value
    }

    fun condition(): Expr.Cond {
        val r = run(0) {
            chain(false) {
                call(0, ::any)
                ws()
            } makes { (it as List<*>)[0] }
        }!!
        end(r.end)
        return r.value as Expr.Cond
    }

    fun template(): Expr.Template {
        val r = run(0) {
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
                    never()
                }
            }
        }!!
        val parts = mutableListOf<Any>()
        for (part in r.value as List<*>) {
            if (part is String && parts.lastOrNull() is String) parts[parts.size - 1] = parts.last() as String + part else parts.add(part!!)
        }
        return Expr.Template(parts.toList())
    }

    fun variables(): List<Any> {
        val r = run(0) {
            repeating(false, true) {
                branch(false) {
                    call(0, ::reference)
                    manual(false) { p ->
                        if (p.eof) return@manual ParsinatorErrorType.EOF
                        val start = p.index
                        p.inc()
                        while (!p.eof && p.char != '$') p.inc()
                        held = text.substring(start, p.index)
                        null
                    }
                    never()
                }
            }
        }!!
        return (r.value as List<*>).map { it!! }
    }

    fun options(): Map<String, Boolean> {
        val r = run(0) {
            repeating(false, true) {
                branch(false) {
                    call(0, ::optionWithValue)
                    call(0, ::option)
                    call(0, ::otherLine)
                    never()
                }
            }
        }!!
        return (r.value as List<*>).filterIsInstance<Pair<*, *>>().associate { it.first as String to it.second as Boolean }
    }

    private fun optionWithValue(base: Int): Result? = run(base) {
        chain(false) {
            indent()
            symbol("--")
            name(false, OPTION, canBeEmpty = false)
            symbol(" ")
            manual(false, excludeFromChains = true) { p -> if (p.eof || p.char == ' ' || p.char == '\n') ParsinatorErrorType.CHAIN_FAIL else null }
            until("\n")
            symbol("\n")
        } makes { ((it as List<*>)[0] as String) to true }
    }

    private fun option(base: Int): Result? = run(base) {
        chain(false) {
            indent()
            symbol("--")
            name(false, OPTION, canBeEmpty = false)
            until("\n")
            symbol("\n")
        } makes { ((it as List<*>)[0] as String) to false }
    }

    private fun otherLine(base: Int): Result? = run(base) {
        chain(false) {
            until("\n")
            symbol("\n")
        } makes { "" }
    }

    private fun ParsinatorBuilder.indent() = manual(false, excludeFromChains = true) { p ->
        if (p.char != ' ') return@manual ParsinatorErrorType.CHAIN_FAIL
        while (p.char == ' ') p.inc()
        null
    }

    fun arguments(options: Map<String, Boolean>): List<Any> {
        val r = run(0) {
            repeating(false, true) {
                branch(false) {
                    call(0) { b -> flagWithEquals(b, options) }
                    call(0) { b -> flagWithValue(b, options) }
                    call(0) { b -> missingValue(b, options) }
                    call(0) { b -> flag(b, options) }
                    call(0, ::unknownFlag)
                    call(0, ::positional)
                    never()
                }
            }
        }!!
        return (r.value as List<*>).map { it!! }
    }

    private fun flagWithEquals(base: Int, options: Map<String, Boolean>): Result? = run(base) {
        chain(false) {
            symbol("--")
            known(options, null)
            symbol("=")
            until(Parser.SEPARATOR)
            symbol(Parser.SEPARATOR)
        } makes {
            val list = it as List<*>
            Flag(list[0] as String, list[1] as String)
        }
    }

    private fun flagWithValue(base: Int, options: Map<String, Boolean>): Result? = run(base) {
        chain(false) {
            symbol("--")
            known(options, true)
            symbol(Parser.SEPARATOR)
            manual(false, excludeFromChains = true) { p -> if (p.eof || p.string.startsWith("--", p.index)) ParsinatorErrorType.CHAIN_FAIL else null }
            until(Parser.SEPARATOR)
            symbol(Parser.SEPARATOR)
        } makes {
            val list = it as List<*>
            Flag(list[0] as String, list[1] as String)
        }
    }

    private fun missingValue(base: Int, options: Map<String, Boolean>): Result? = run(base) {
        chain(false) {
            symbol("--")
            known(options, true)
            symbol(Parser.SEPARATOR)
        } makes { throw Config.ConfigException("--${(it as List<*>)[0]} needs a value") }
    }

    private fun flag(base: Int, options: Map<String, Boolean>): Result? = run(base) {
        chain(false) {
            symbol("--")
            known(options, false)
            symbol(Parser.SEPARATOR)
        } makes { Flag((it as List<*>)[0] as String, "true") }
    }

    private fun unknownFlag(base: Int): Result? = run(base) {
        chain(false) {
            symbol("--")
            until(Parser.SEPARATOR)
        } makes { throw Config.ConfigException("unknown option --${(it as List<*>)[0]}, see help") }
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

    private fun positional(base: Int): Result? = run(base) {
        chain(false) {
            manual(false, excludeFromChains = true) { p -> if (p.string.startsWith("--", p.index)) ParsinatorErrorType.CHAIN_FAIL else null }
            until(Parser.SEPARATOR)
            symbol(Parser.SEPARATOR)
        } makes { (it as List<*>)[0] }
    }

    fun version(): List<String> {
        val r = run(0) {
            chain(false) {
                until(".")
                call(0, ::moreVersion)
            } makes {
                val list = it as List<*>
                listOf(list[0] as String) + (list[1] as List<*>).map { s -> s as String }
            }
        }!!
        val parts = (r.value as List<*>).map { it as String }.toMutableList()
        if (text.isEmpty()) return parts
        while (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeLast()
        return parts
    }

    fun list(): List<String> {
        val r = run(0) {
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
                    never()
                }
            }
        }!!
        return (r.value as List<*>).filterIsInstance<String>()
    }

    private fun moreVersion(base: Int): Result? = run(base) {
        repeating(false, true) {
            symbol(".")
            until(".")
        }
    }

    private fun ParsinatorBuilder.until(vararg stops: String) = manual(false) { p ->
        val start = p.index
        while (!p.eof && stops.none { p.string.startsWith(it, p.index) }) p.inc()
        if (stops.size > 1 && (p.eof || !p.string.startsWith(stops[0], p.index))) return@manual ParsinatorErrorType.CHAIN_FAIL
        held = p.string.substring(start, p.index)
        null
    }

    private fun reference(base: Int): Result? = run(base) {
        chain(false) {
            symbol("\${")
            name(false, VARIABLE, canBeEmpty = false)
            symbol("}")
        } makes { Reference((it as List<*>)[0] as String) }
    }

    private fun alternatives(base: Int): Result? = run(base) {
        chain(false) {
            call(base, ::operand)
            call(base, ::moreAlternatives)
        } makes {
            val list = it as List<*>
            val first = list[0] as Expr.Value
            val rest = (list[1] as List<*>).map { v -> v as Expr.Value }
            if (rest.isEmpty()) first else Expr.Alt(listOf(first) + rest)
        }
    }

    private fun moreAlternatives(base: Int): Result? = run(base) {
        repeating(false, true) {
            ws()
            symbol("|")
            ws()
            call(base, ::operand)
        }
    }

    private fun operand(base: Int): Result? = run(base) {
        branch(false) {
            string(base) makes { (it as String?)?.let { s -> Expr.Lit(JsonPrimitive(s)) } }
            word(Regex("-?\\d+")) makes { (it as String?)?.let { s -> Expr.Lit(JsonPrimitive(s.toLong())) } }
            word(Regex("true|false")) makes { (it as String?)?.let { s -> Expr.Lit(JsonPrimitive(s.toBoolean())) } }
            call(base, ::path)
            fail(base) { pos -> found(pos)?.let { "expected a value, found '$it'" } ?: "expected a value" }
        }
    }

    private fun path(base: Int): Result? = run(base) {
        chain(false) {
            call(base, ::head)
            call(base, ::steps)
        } makes {
            val list = it as List<*>
            val head = list[0] as Head
            Expr.Path(head.name, head.context, (list[1] as List<*>).map { s -> s as Expr.Step })
        }
    }

    private fun head(base: Int): Result? = run(base) {
        branch(false) {
            call(base, ::contextHead)
            name() makes { Head(it as String, false) }
            never()
        }
    }

    private fun contextHead(base: Int): Result? = run(base) {
        chain(false) {
            symbol("@")
            branch(false) {
                name()
                expect(base, "a name")
            }
        } makes { Head((it as List<*>)[0] as String, true) }
    }

    private fun steps(base: Int): Result? = run(base) {
        repeating(false, true) {
            branch(false) {
                call(base, ::field)
                call(base, ::bracket)
                never()
            }
        }
    }

    private fun field(base: Int): Result? = run(base) {
        chain(false) {
            symbol(".")
            branch(false) {
                name()
                expect(base, "a field name after '.'")
            }
        } makes { Expr.Field((it as List<*>)[0] as String) }
    }

    private fun bracket(base: Int): Result? = run(base) {
        chain(false) {
            symbol("[")
            ws()
            branch(false) {
                call(base, ::all)
                call(base, ::index)
                call(base, ::filter)
                never()
            }
        } makes { (it as List<*>)[0] }
    }

    private fun all(base: Int): Result? = run(base) {
        chain(false) {
            symbol("*")
            ws()
            branch(false) {
                symbol("]")
                expect(base, "']'")
            }
        } makes { Expr.All }
    }

    private fun index(base: Int): Result? = run(base) {
        chain(false) {
            word(Regex("\\d+"))
            ws()
            symbol("]")
        } makes { Expr.Index(((it as List<*>)[0] as String).toInt()) }
    }

    private fun filter(base: Int): Result? = run(base) {
        chain(false) {
            call(base, ::test)
            call(base, ::moreTests)
            symbol("]")
        } makes {
            val list = it as List<*>
            Expr.Filter(listOf(list[0] as Expr.Test) + (list[1] as List<*>).map { t -> t as Expr.Test })
        }
    }

    private fun moreTests(base: Int): Result? = run(base) {
        repeating(false, true) {
            symbol(",")
            call(base, ::test)
        }
    }

    private fun test(base: Int): Result? = run(base) {
        chain(false) {
            ws()
            branch(false) {
                name()
                expect(base, "a field name to filter on")
            }
            filterOperator(base)
            filterValue(base)
        } makes {
            val list = it as List<*>
            Expr.Test(list[0] as String, list[1] as String, list[2] as Expr.Template)
        }
    }

    private fun any(base: Int): Result? = run(base) {
        chain(false) {
            call(base, ::every)
            call(base, ::moreAny)
        } makes {
            val list = it as List<*>
            val rest = (list[1] as List<*>).map { c -> c as Expr.Cond }
            if (rest.isEmpty()) list[0] else Expr.Any(listOf(list[0] as Expr.Cond) + rest)
        }
    }

    private fun moreAny(base: Int): Result? = run(base) {
        repeating(false, true) {
            ws()
            keyword("or", true)
            call(base, ::every)
        }
    }

    private fun every(base: Int): Result? = run(base) {
        chain(false) {
            call(base, ::unary)
            call(base, ::moreEvery)
        } makes {
            val list = it as List<*>
            val rest = (list[1] as List<*>).map { c -> c as Expr.Cond }
            if (rest.isEmpty()) list[0] else Expr.Every(listOf(list[0] as Expr.Cond) + rest)
        }
    }

    private fun moreEvery(base: Int): Result? = run(base) {
        repeating(false, true) {
            ws()
            keyword("and", true)
            call(base, ::unary)
        }
    }

    private fun unary(base: Int): Result? = run(base) {
        branch(false) {
            call(base, ::negated)
            call(base, ::group)
            call(base, ::comparison)
            never()
        }
    }

    private fun negated(base: Int): Result? = run(base) {
        chain(false) {
            ws()
            keyword("not", true)
            call(base, ::unary)
        } makes { Expr.Not((it as List<*>)[0] as Expr.Cond) }
    }

    private fun group(base: Int): Result? = run(base) {
        chain(false) {
            ws()
            symbol("(")
            call(base, ::any)
            ws()
            branch(false) {
                symbol(")")
                expect(base, "')'")
            }
        } makes { (it as List<*>)[0] }
    }

    private fun comparison(base: Int): Result? = run(base) {
        chain(false) {
            ws()
            call(base, ::alternatives)
            ws()
            branch(false) {
                keyword("exists") makes { Tail("exists") }
                keyword("missing") makes { Tail("missing") }
                call(base, ::equality)
                call(base, ::matches)
                fail(base) { pos -> found(pos)?.let { "expected exists, missing, ==, != or matches, found '$it'" } ?: "expected exists, missing, ==, != or matches" }
            }
        } makes {
            val list = it as List<*>
            val value = list[0] as Expr.Value
            val tail = list[1] as Tail
            when (tail.kind) {
                "exists" -> Expr.Exists(value, true)
                "missing" -> Expr.Exists(value, false)
                "compare" -> Expr.Compare(value, tail.op == "==", tail.literal)
                else -> matchesOf(value, tail.literal, base)
            }
        }
    }

    private fun equality(base: Int): Result? = run(base) {
        chain(false) {
            branch(false) {
                token(false, "==", false)
                token(false, "!=", false)
                never()
            }
            call(base, ::literal)
        } makes {
            val list = it as List<*>
            Tail("compare", list[1] as String, list[0] as String)
        }
    }

    private fun matches(base: Int): Result? = run(base) {
        chain(false) {
            keyword("matches", true)
            call(base, ::literal)
        } makes { Tail("matches", (it as List<*>)[0] as String) }
    }

    private fun literal(base: Int): Result? = run(base) {
        chain(false) {
            ws()
            branch(false) {
                string(base)
                name()
                fail(base) { "expected a value to compare with" }
            }
        } makes { (it as List<*>)[0] }
    }

    private fun matchesOf(value: Expr.Value, regex: String, base: Int): Expr.Matches = try {
        Expr.Matches(value, Pattern.compile(regex))
    } catch (e: PatternSyntaxException) {
        throw error(base, "bad regex '$regex': ${e.description}")
    }

    private fun run(base: Int, rule: ParsinatorBuilder.() -> Unit): Result? {
        val parser = Parsinator(FLAGS, rule)
        return try {
            val value = parser.parse(text.substring(base))
            Result(value, base + parser.index)
        } catch (e: ParsinatorParseException) {
            null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }

    private fun ParsinatorBuilder.call(base: Int, rule: (Int) -> Result?) = manual(false) { p ->
        val r = rule(base + p.index) ?: return@manual ParsinatorErrorType.CHAIN_FAIL
        held = r.value
        p.inc(r.end - base - p.index)
        null
    }

    private fun ParsinatorBuilder.ws() = manual(false, excludeFromChains = true) { p ->
        while (!p.eof && SPACE.matches(p.char.toString())) p.inc()
        null
    }

    private fun ParsinatorBuilder.symbol(s: String) = token(false, s, false, true)

    private fun ParsinatorBuilder.name() = name(false, WORD, canBeEmpty = false)

    private fun ParsinatorBuilder.never() = name(false, NEVER, canBeEmpty = false)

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

    private fun ParsinatorBuilder.string(base: Int) = manual(false) { p ->
        val quote = p.char
        if (quote != '\'' && quote != '"') return@manual ParsinatorErrorType.CHAIN_FAIL
        held = readString(base + p.index)
        p.inc(stringEnd(base + p.index) - base - p.index)
        null
    }

    private fun ParsinatorBuilder.filterOperator(base: Int) = manual(false) { p ->
        val pos = base + p.index
        val op = OPERATORS.firstOrNull { text.startsWith(it, pos) }
            ?: throw error(pos, found(pos)?.let { "expected a filter operator (= != ~= !~= ^= !^=), found '$it'" } ?: "expected a filter operator (= != ~= !~= ^= !^=) at the end")
        if (op !in FILTER_OPERATORS) throw error(pos, "'$op' is not a filter operator, use = != ~= !~= ^= or !^=")
        held = op
        p.inc(op.length)
        null
    }

    private fun ParsinatorBuilder.filterValue(base: Int) = manual(false) { p ->
        val start = base + p.index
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

    private fun ParsinatorBuilder.expect(base: Int, what: String) = fail(base) { pos -> found(pos)?.let { "expected $what, found '$it'" } ?: "expected $what at the end" }

    private fun ParsinatorBuilder.fail(base: Int, message: (Int) -> String) = manual(false) { p ->
        val pos = base + p.index
        throw error(pos, message(pos))
    }

    private fun end(pos: Int) {
        if (pos < text.length) throw error(pos, "unexpected '${found(pos)}'")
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
        private val NEVER = Regex("(?!)")
        private val OPERATORS = listOf("!~=", "!^=", "==", "!=", "~=", "^=", "=")
        private val FILTER_OPERATORS = setOf("=", "!=", "~=", "!~=", "^=", "!^=")

        internal fun wordAt(s: String, start: Int): String? {
            var i = start
            while (i < s.length && WORD.matches(s[i].toString())) i++
            return if (i == start) null else s.substring(start, i)
        }
    }
}
