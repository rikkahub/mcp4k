package mcp4k.util

/**
 * RFC 6570 URI 模板，用于展开资源模板或从 URI 反解变量。
 *
 * 变量值可以是 [String] 或 `List<String>`。
 */
class UriTemplate(private val template: String) {
    private class Expression(val operator: Char?, val names: List<String>, val exploded: Boolean)

    /** 字面量为 String，表达式为 [Expression]。 */
    private val parts: List<Any>

    val variableNames: List<String> get() = parts.flatMap { (it as? Expression)?.names.orEmpty() }

    init {
        require(template.length <= MAX_LENGTH) { "Template exceeds maximum length of $MAX_LENGTH characters" }
        parts = parse()
        require(parts.count { it is Expression } <= MAX_EXPRESSIONS) { "Template contains too many expressions (max $MAX_EXPRESSIONS)" }
    }

    private fun parse(): List<Any> = buildList {
        var position = 0
        while (position < template.length) {
            val open = template.indexOf('{', position)
            if (open < 0) {
                add(template.substring(position))
                break
            }
            if (open > position) add(template.substring(position, open))
            val close = template.indexOf('}', open)
            require(close >= 0) { "Unclosed template expression" }
            val body = template.substring(open + 1, close)
            val operator = body.firstOrNull()?.takeIf { it in OPERATORS }
            val names = (if (operator == null) body else body.drop(1)).split(',')
                .map { it.replace("*", "").trim() }.filter { it.isNotEmpty() }
            add(Expression(operator, names, '*' in body))
            position = close + 1
        }
    }

    fun expand(variables: Map<String, Any>): String = buildString {
        var hasQuery = false
        for (part in parts) {
            if (part !is Expression) {
                append(part)
                continue
            }
            var expanded = expand(part, variables)
            if (expanded.isEmpty()) continue
            if (part.operator == '?' || part.operator == '&') {
                if (hasQuery) expanded = expanded.replaceFirst('?', '&')
                hasQuery = true
            }
            append(expanded)
        }
    }

    private fun expand(part: Expression, variables: Map<String, Any>): String {
        val reserved = part.operator == '+' || part.operator == '#'
        val values = part.names.mapNotNull { name -> variables[name]?.let { name to valuesOf(name, it).map { v -> encode(v, reserved) } } }
        if (values.isEmpty()) return ""
        return when (part.operator) {
            '?', '&' -> part.operator + values.joinToString("&") { (name, items) -> "$name=${items.joinToString(",")}" }
            '#' -> "#" + values.joinToString(",") { it.second.joinToString(",") }
            '.', '/' -> values.joinToString("") { (_, items) -> items.joinToString("") { "${part.operator}$it" } }
            else -> values.joinToString(",") { it.second.joinToString(",") }
        }
    }

    private fun valuesOf(name: String, value: Any): List<String> = when (value) {
        is Iterable<*> -> value.map { it.toString() }
        else -> listOf(value.toString())
    }.onEach { require(it.length <= MAX_LENGTH) { "Value of '$name' exceeds maximum length of $MAX_LENGTH characters" } }

    /** 从 [uri] 反解变量；不匹配时返回 null。取值保持 URI 中的原样，不做百分号解码。 */
    fun match(uri: String): Map<String, Any>? {
        require(uri.length <= MAX_LENGTH) { "URI exceeds maximum length of $MAX_LENGTH characters" }
        // 每组捕获对应一个变量，或一次性对应逗号分隔的多个变量
        val groups = mutableListOf<Pair<List<String>, Boolean>>()
        val pattern = buildString {
            append('^')
            for (part in parts) {
                if (part !is Expression) append(literalPattern(part as String)) else appendPattern(part, groups)
            }
            append('$')
        }
        val match = Regex(pattern).find(uri) ?: return null
        return buildMap {
            groups.forEachIndexed { index, (names, exploded) ->
                val value = match.groupValues[index + 1]
                when {
                    names.size > 1 -> value.split(',').forEachIndexed { i, item -> put(names[i], item) }
                    exploded && ',' in value -> put(names.single(), value.split(','))
                    else -> put(names.single(), value)
                }
            }
        }
    }

    private fun StringBuilder.appendPattern(part: Expression, groups: MutableList<Pair<List<String>, Boolean>>) {
        val names = part.names.ifEmpty { return }
        if (part.operator == '?' || part.operator == '&') {
            names.forEachIndexed { index, name ->
                append(if (index == 0) "\\" + part.operator else "&").append(escape(name)).append("=([^&]+)")
                groups += listOf(name) to part.exploded
            }
            return
        }
        if (part.operator == null && !part.exploded && names.size > 1) {
            append("([^/,]+(?:,[^/,]*){0,${names.size - 1}}?)")
            groups += names to false
            return
        }
        val list = if (part.exploded) "([^/,]+(?:,[^/,]+)*)" else "([^/,]+)"
        append(
            when (part.operator) {
                '+', '#' -> "(.+)"
                '.' -> "\\.([^/,]+)"
                '/' -> "/$list"
                else -> list
            },
        )
        groups += listOf(names.first()) to part.exploded
    }

    /** 非 ASCII 字面量同时匹配其原文与百分号编码。 */
    private fun literalPattern(literal: String): String = buildString {
        var i = 0
        while (i < literal.length) {
            val size = if (literal[i].isHighSurrogate() && i + 1 < literal.length) 2 else 1
            val char = literal.substring(i, i + size)
            if (char.length == 1 && char[0] in '!'..'~') append(escape(char)) else append("(?:$char|${encode(char, false)})")
            i += size
        }
    }

    override fun toString(): String = template

    companion object {
        private const val OPERATORS = "+#./?&"
        private const val MAX_LENGTH = 1_000_000
        private const val MAX_EXPRESSIONS = 10_000
        private const val UNRESERVED = "-_.!~*'()"
        private const val RESERVED = ";/?:@&=+$,#"

        /** 字符串中是否含有模板表达式。 */
        fun isTemplate(value: String): Boolean = Regex("\\{[^}\\s]+\\}").containsMatchIn(value)

        private fun escape(text: String) = text.replace(Regex("[.*+?^\${}()|\\[\\]\\\\]")) { "\\" + it.value }

        private fun encode(value: String, keepReserved: Boolean): String = buildString {
            for (byte in value.encodeToByteArray()) {
                val char = (byte.toInt() and 0xFF).toChar()
                val plain = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in UNRESERVED ||
                    keepReserved && char in RESERVED
                if (plain) append(char) else append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
    }
}
