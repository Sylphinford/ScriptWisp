package io.github.sylphinford.scriptwisp.engine

import kotlin.math.abs
import kotlin.random.Random

class EvalException(message: String) : Exception(message)

/** 模板替换（{{key}}）与条件表达式求值（白名单运算符，不做任何 eval）。 */
object TemplateEval {
    private val WHOLE = Regex("^\\{\\{\\s*(.*?)\\s*\\}\\}$", RegexOption.DOT_MATCHES_ALL)
    private val INLINE = Regex("\\{\\{\\s*(.*?)\\s*\\}\\}")
    private val IDENT = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun isIdentifier(s: String): Boolean = IDENT.matches(s)

    fun format(value: Any?): String = when (value) {
        null -> ""
        is Double -> if (abs(value - Math.rint(value)) < 1e-9) value.toLong().toString() else value.toString()
        is Float -> format(value.toDouble())
        else -> value.toString()
    }

    /** 随机函数 {{pick:a|b|c}}：每次渲染随机选一个词；不是 pick 函数时返回 null。 */
    private fun pick(expr: String): String? {
        if (!expr.startsWith("pick:")) return null
        val items = expr.substring(5).split('|').map { it.trim() }.filter { it.isNotEmpty() }
        if (items.isEmpty()) throw EvalException("pick 列表为空")
        return items[Random.nextInt(items.size)]
    }

    /** 整串占位符保留原始类型；混在文本中按字符串拼接。 */
    fun render(value: Any?, vars: Map<String, Any?>): Any? {
        if (value !is String) return value
        val whole = WHOLE.matchEntire(value.trim())
        if (whole != null) {
            val expr = whole.groupValues[1].trim()
            if (isIdentifier(expr)) {
                if (!vars.containsKey(expr)) throw EvalException("未定义的设置项: $expr")
                return vars[expr]
            }
            pick(expr)?.let { return it }
            return evaluateCondition(expr, vars)
        }
        if (!value.contains("{{")) return value
        return INLINE.replace(value) { match ->
            val expr = match.groupValues[1].trim()
            val resolved: Any? = if (isIdentifier(expr)) {
                if (!vars.containsKey(expr)) throw EvalException("未定义的设置项: $expr")
                vars[expr]
            } else {
                pick(expr) ?: evaluateCondition(expr, vars)
            }
            format(resolved)
        }
    }

    fun renderString(value: Any?, vars: Map<String, Any?>): String = format(render(value, vars))

    fun renderLong(value: Any?, vars: Map<String, Any?>, what: String): Long {
        val resolved = render(value, vars)
        return when (resolved) {
            is Number -> resolved.toLong()
            is String -> resolved.trim().toLongOrNull()
                ?: resolved.trim().toDoubleOrNull()?.toLong()
                ?: throw EvalException("$what 需要整数，实际为: $resolved")
            else -> throw EvalException("$what 需要整数，实际为: $resolved")
        }
    }

    fun renderDouble(value: Any?, vars: Map<String, Any?>, what: String): Double {
        val resolved = render(value, vars)
        return when (resolved) {
            is Number -> resolved.toDouble()
            is String -> resolved.trim().toDoubleOrNull()
                ?: throw EvalException("$what 需要数字，实际为: $resolved")
            else -> throw EvalException("$what 需要数字，实际为: $resolved")
        }
    }

    fun evaluateCondition(source: String, vars: Map<String, Any?>): Boolean {
        var expr = source.trim()
        val wrapped = WHOLE.matchEntire(expr)
        if (wrapped != null) expr = wrapped.groupValues[1].trim()
        if (expr.isEmpty()) throw EvalException("条件为空")
        return truthy(ConditionParser(expr, vars).parse())
    }

    private fun truthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        else -> true
    }
}

private data class Tok(val kind: String, val text: String, val value: Any? = null)

private class ConditionParser(src: String, private val vars: Map<String, Any?>) {
    private val tokens: List<Tok> = tokenize(src)
    private var pos = 0

    fun parse(): Any? {
        if (tokens.isEmpty()) throw EvalException("条件为空")
        val value = parseOr()
        val extra = peek()
        if (extra != null) throw EvalException("条件里有无法识别的内容: ${extra.text}")
        return value
    }

    private fun peek(): Tok? = tokens.getOrNull(pos)

    private fun next(): Tok? = tokens.getOrNull(pos++)

    private fun matchOp(op: String): Boolean {
        val t = peek()
        if (t != null && t.kind == "op" && t.text == op) {
            pos++
            return true
        }
        return false
    }

    private fun parseOr(): Any? {
        var left = parseAnd()
        while (matchOp("||")) {
            val right = parseAnd()
            left = truthyOf(left) || truthyOf(right)
        }
        return left
    }

    private fun parseAnd(): Any? {
        var left = parseNot()
        while (matchOp("&&")) {
            val right = parseNot()
            left = truthyOf(left) && truthyOf(right)
        }
        return left
    }

    private fun parseNot(): Any? {
        if (matchOp("!")) return !truthyOf(parseNot())
        return parseComparison()
    }

    private fun parseComparison(): Any? {
        val left = parsePrimary()
        val op = peek()
        if (op != null && op.kind == "op" && op.text in COMPARE_OPS) {
            pos++
            val right = parsePrimary()
            return compare(op.text, left, right)
        }
        return left
    }

    private fun parsePrimary(): Any? {
        val tok = next() ?: throw EvalException("条件不完整")
        return when (tok.kind) {
            "num", "str" -> tok.value
            "(" -> {
                val value = parseOr()
                val close = next()
                if (close == null || close.kind != ")") throw EvalException("条件里的括号不配对")
                value
            }
            "ident" -> when (tok.text) {
                "true" -> true
                "false" -> false
                "null" -> null
                else -> if (vars.containsKey(tok.text)) vars[tok.text]
                else throw EvalException("条件引用了未定义的设置项: ${tok.text}")
            }
            else -> throw EvalException("条件里有无法识别的内容: ${tok.text}")
        }
    }

    private fun compare(op: String, left: Any?, right: Any?): Boolean {
        if (left is Number && right is Number) {
            val a = left.toDouble()
            val b = right.toDouble()
            return when (op) {
                "==" -> a == b
                "!=" -> a != b
                ">" -> a > b
                "<" -> a < b
                ">=" -> a >= b
                "<=" -> a <= b
                else -> false
            }
        }
        if (op == "==" || op == "!=") {
            val eq: Boolean = when {
                left == null && right == null -> true
                left == null || right == null -> false
                left is Boolean && right is Boolean -> left == right
                left is String && right is String -> left == right
                else -> left.toString() == right.toString()
            }
            return if (op == "==") eq else !eq
        }
        if (left is String && right is String) {
            val cmp = left.compareTo(right)
            return when (op) {
                ">" -> cmp > 0
                "<" -> cmp < 0
                ">=" -> cmp >= 0
                "<=" -> cmp <= 0
                else -> false
            }
        }
        throw EvalException("无法比较: $left $op $right")
    }

    private fun truthyOf(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        else -> true
    }

    companion object {
        private val COMPARE_OPS = setOf("==", "!=", ">", "<", ">=", "<=")

        private fun tokenize(src: String): List<Tok> {
            val out = ArrayList<Tok>()
            var i = 0
            val n = src.length
            while (i < n) {
                val c = src[i]
                when {
                    c.isWhitespace() -> i++
                    c == '(' -> { out.add(Tok("(", "(")); i++ }
                    c == ')' -> { out.add(Tok(")", ")")); i++ }
                    c == '\'' || c == '"' -> {
                        val quote = c
                        val sb = StringBuilder()
                        i++
                        var closed = false
                        while (i < n) {
                            val ch = src[i]
                            if (ch == '\\' && i + 1 < n) {
                                sb.append(src[i + 1])
                                i += 2
                                continue
                            }
                            if (ch == quote) { closed = true; i++; break }
                            sb.append(ch)
                            i++
                        }
                        if (!closed) throw EvalException("条件里的引号未配对")
                        out.add(Tok("str", sb.toString(), sb.toString()))
                    }
                    c.isDigit() || (c == '-' && i + 1 < n && src[i + 1].isDigit()) -> {
                        val start = i
                        if (src[i] == '-') i++
                        while (i < n && (src[i].isDigit() || src[i] == '.')) i++
                        val text = src.substring(start, i)
                        val num = text.toDoubleOrNull() ?: throw EvalException("非法数字: $text")
                        out.add(Tok("num", text, num))
                    }
                    c.isLetter() || c == '_' -> {
                        val start = i
                        while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                        val text = src.substring(start, i)
                        out.add(Tok("ident", text))
                    }
                    else -> {
                        val two = if (i + 1 < n) src.substring(i, i + 2) else ""
                        when {
                            two in setOf("==", "!=", ">=", "<=", "&&", "||") -> {
                                out.add(Tok("op", two)); i += 2
                            }
                            c == '=' -> { out.add(Tok("op", "==")); i++ }
                            c == '!' || c == '>' || c == '<' -> { out.add(Tok("op", c.toString())); i++ }
                            else -> throw EvalException("条件里有非法字符: $c")
                        }
                    }
                }
            }
            return out
        }
    }
}
