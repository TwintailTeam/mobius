package app.twintaillauncher.mobius.lang

import com.google.gson.JsonElement
import java.util.regex.Pattern

object Expr {
    sealed interface Value

    @JvmRecord
    data class Alt(val options: List<Value>) : Value

    @JvmRecord
    data class Lit(val value: JsonElement) : Value

    @JvmRecord
    data class Path(val head: String, val context: Boolean, val steps: List<Step>) : Value {
        fun endsWithAll(): Boolean = steps.isNotEmpty() && steps.last() is All

        fun withoutLast(): Path = Path(head, context, steps.subList(0, steps.size - 1))
    }

    sealed interface Step

    @JvmRecord
    data class Field(val name: String) : Step

    @JvmRecord
    data class Index(val index: Int) : Step

    data object All : Step

    @JvmRecord
    data class Filter(val tests: List<Test>) : Step

    @JvmRecord
    data class Test(val field: String, val op: String, val value: Template)

    @JvmRecord
    data class Template(val parts: List<kotlin.Any>)

    sealed interface Cond

    @JvmRecord
    data class Any(val options: List<Cond>) : Cond

    @JvmRecord
    data class Every(val parts: List<Cond>) : Cond

    @JvmRecord
    data class Not(val inner: Cond) : Cond

    @JvmRecord
    data class Exists(val value: Value, val present: Boolean) : Cond

    @JvmRecord
    data class Compare(val value: Value, val equal: Boolean, val literal: String) : Cond

    @JvmRecord
    data class Matches(val value: Value, val pattern: Pattern) : Cond
}
