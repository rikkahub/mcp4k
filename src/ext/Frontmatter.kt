package mcp4k.ext

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mcp4k.types.McpException
import mcp4k.util.EmptyJsonObject

class FrontmatterException(message: String, val line: Int? = null) :
    McpException(if (line == null) message else "line $line: $message")

internal class SkillMarkdown(val yaml: String, val body: String)

internal fun splitFrontmatter(markdown: String): SkillMarkdown {
    val text = markdown.replace("\r\n", "\n").removePrefix("\uFEFF")
    if (!text.startsWith("---\n")) throw FrontmatterException("SKILL.md must begin with a \"---\" line", 1)
    var start = 4
    while (start <= text.length) {
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        val line = text.substring(start, end)
        if (line.startsWith("---") && line.drop(3).all { it.isBlankChar }) {
            return SkillMarkdown(text.substring(4, start), text.substring(minOf(end + 1, text.length)))
        }
        start = end + 1
    }
    throw FrontmatterException("frontmatter has no closing \"---\" line")
}

private val Char.isBlankChar get() = this == ' ' || this == '\t'
private fun String.trimBlanksStart() = trimStart(' ', '\t')
private fun String.trimBlanksEnd() = trimEnd(' ', '\t')

/** 解析 frontmatter 用到的 YAML 子集；超出子集的写法一律报错，而不是猜测其含义。 */
internal fun parseFrontmatter(yaml: String, firstLine: Int = 1): JsonObject = FrontmatterParser(yaml, firstLine).parseDocument()

private const val MAX_DEPTH = 32
private const val TAB_INDENT = "tabs cannot be used for indentation"
private const val UNCLOSED_QUOTE = "a quoted value must close on the same line (multi-line quoted values are not supported)"
private const val UNCLOSED_FLOW = "a flow collection must close on the same line"
private const val FLOW_SEPARATORS = " \t,[]{}"

private class FrontmatterParser(yaml: String, firstLine: Int) {
    private class Line(val number: Int, val indent: Int, val text: String, val raw: String) {
        val isTabIndented get() = raw.getOrNull(indent) == '\t'
    }

    private class KeyMatch(val key: String, val rest: String)
    private class Parsed<T>(val value: T, val end: Int)

    private val lines = yaml.removeSuffix("\n").split('\n').mapIndexedTo(mutableListOf()) { index, raw ->
        Line(firstLine + index, raw.takeWhile { it == ' ' }.length, raw.trimBlanksStart(), raw)
    }
    private var index = 0

    private fun fail(message: String, line: Int?): Nothing = throw FrontmatterException(message, line)

    fun parseDocument(): JsonObject {
        val first = peek() ?: return EmptyJsonObject
        if (first.text.startsWith('\uFEFF')) fail("a byte order mark inside the frontmatter is not supported", first.number)
        if (isSequenceItem(first.text) || matchKey(first.text, first.number) == null) {
            fail("frontmatter must be a mapping of keys to values", first.number)
        }
        val map = parseMapping(first.indent, 0)
        peek()?.let { fail("unexpected content", it.number) }
        return map
    }

    /** 跳过空行与注释，返回下一行但不消费。 */
    private fun peek(): Line? {
        while (index < lines.size && (lines[index].text.isEmpty() || lines[index].text.startsWith('#'))) index++
        return lines.getOrNull(index)?.also { if (it.isTabIndented) fail(TAB_INDENT, it.number) }
    }

    private fun isSequenceItem(text: String) = text.startsWith('-') && (text.length == 1 || text[1].isBlankChar)

    private fun checkDepth(depth: Int, line: Int?) {
        if (depth > MAX_DEPTH) fail("nesting deeper than $MAX_DEPTH levels is not supported", line)
    }

    private fun parseMapping(indent: Int, depth: Int): JsonObject {
        checkDepth(depth, lines.getOrNull(index)?.number)
        val map = LinkedHashMap<String, JsonElement>()
        while (true) {
            val line = peek() ?: break
            if (line.indent < indent) break
            if (line.indent > indent) fail("unexpected indentation", line.number)
            if (isSequenceItem(line.text)) break
            val match = matchKey(line.text, line.number) ?: fail("expected \"key: value\"", line.number)
            if (match.key in map) fail("duplicate key \"${match.key}\"", line.number)
            index++
            map[match.key] = parseValue(match.rest, line, indent, depth + 1, allowCompactSequence = true)
        }
        return JsonObject(map)
    }

    private fun parseSequence(indent: Int, depth: Int): JsonArray {
        checkDepth(depth, lines.getOrNull(index)?.number)
        val items = mutableListOf<JsonElement>()
        while (true) {
            val line = peek() ?: break
            if (line.indent < indent) break
            if (line.indent > indent) fail("unexpected indentation", line.number)
            if (!isSequenceItem(line.text)) break
            val after = line.text.substring(1)
            val rest = after.trimBlanksStart()
            if (rest.isNotEmpty() && !rest.startsWith('#') && (isSequenceItem(rest) || matchKey(rest, line.number) != null)) {
                val padding = after.substring(0, after.length - rest.length)
                if ('\t' in padding) fail(TAB_INDENT, line.number)
                // "- key: value"：把破折号之后的部分当作一个缩进更深的行重新解析
                val column = line.indent + 1 + padding.length
                lines[index] = Line(line.number, column, rest, line.raw)
                items += if (isSequenceItem(rest)) parseSequence(column, depth + 1) else parseMapping(column, depth + 1)
                continue
            }
            index++
            items += parseValue(rest, line, indent, depth + 1, allowCompactSequence = false)
        }
        return JsonArray(items)
    }

    private fun parseValue(rest: String, line: Line, parentIndent: Int, depth: Int, allowCompactSequence: Boolean): JsonElement {
        val number = line.number
        if (rest.isEmpty() || rest.startsWith('#')) {
            val next = peek() ?: return JsonNull
            if (next.indent > parentIndent) return parseIndented(next, parentIndent, depth)
            if (allowCompactSequence && next.indent == parentIndent && isSequenceItem(next.text)) return parseSequence(parentIndent, depth)
            return JsonNull
        }
        return when (val first = rest[0]) {
            '|', '>' -> JsonPrimitive(parseBlockScalar(rest, number, parentIndent))
            '"', '\'' -> readQuoted(rest, 0, number).let {
                expectOnlyComment(rest.substring(it.end), number)
                JsonPrimitive(it.value)
            }
            '[', '{' -> readFlow(rest, 0, number, depth).let {
                expectOnlyComment(rest.substring(it.end), number)
                it.value
            }
            '&', '*', '!' -> fail("anchors, aliases and tags are not supported", number)
            '%', '@', '`', ',', ']', '}' -> fail("\"$first\" cannot start a plain value; quote it", number)
            else -> {
                if (isSequenceItem(rest) || first == '?' && (rest.length == 1 || rest[1].isBlankChar)) {
                    fail("a nested collection must start on its own line", number)
                }
                parsePlain(rest, number, parentIndent)
            }
        }
    }

    private fun parseIndented(line: Line, parentIndent: Int, depth: Int): JsonElement {
        if (isSequenceItem(line.text)) return parseSequence(line.indent, depth)
        if (matchKey(line.text, line.number) != null) return parseMapping(line.indent, depth)
        index++
        return parseValue(line.text, line, parentIndent, depth, allowCompactSequence = false)
    }

    /** 不带引号的值，可以续行。 */
    private fun parsePlain(first: String, number: Int, parentIndent: Int): JsonElement {
        fun part(text: String, line: Int): String = stripComment(text).also {
            for (i in it.indices) {
                if (it[i] == ':' && (i + 1 == it.length || it[i + 1].isBlankChar)) {
                    fail("a plain value cannot contain \": \"; quote the value", line)
                }
            }
        }

        val value = StringBuilder(part(first, number))
        var commented = commentStart(first) >= 0
        var blanks = 0
        while (index < lines.size) {
            val next = lines[index]
            if (next.text.isEmpty()) {
                blanks++
                index++
                continue
            }
            if (next.indent <= parentIndent || next.text.startsWith('#')) break
            if (next.isTabIndented) fail(TAB_INDENT, next.number)
            if (commented) fail("a comment ends a plain value; quote a value that continues past it", next.number)
            value.append(if (blanks > 0) "\n".repeat(blanks) else " ").append(part(next.text, next.number))
            commented = commentStart(next.text) >= 0
            blanks = 0
            index++
        }
        return resolvePlain(value.toString(), number)
    }

    private fun parseBlockScalar(header: String, number: Int, parentIndent: Int): String {
        val chomping = header.getOrNull(1)?.takeIf { it == '+' || it == '-' }
        val after = header.substring(if (chomping == null) 1 else 2)
        if (after.trimBlanksStart().let { it.isNotEmpty() && !(it.startsWith('#') && after[0].isBlankChar) }) {
            val indicator = after[0].isDigit()
            fail(if (indicator) "block scalar indentation indicators are not supported" else "invalid block scalar header", number)
        }
        val contents = mutableListOf<String>()
        var contentIndent = -1
        var leadingWidth = 0
        while (index < lines.size) {
            val next = lines[index]
            val spacesOnly = next.indent == next.raw.length
            if (contentIndent == -1 && !spacesOnly && next.indent > parentIndent) {
                contentIndent = next.indent
                if (leadingWidth > contentIndent) {
                    fail("a leading blank line is indented more than the block scalar content", next.number)
                }
            }
            when {
                contentIndent != -1 && next.indent >= contentIndent -> contents += next.raw.substring(contentIndent)
                spacesOnly -> {
                    if (contentIndent == -1) leadingWidth = maxOf(leadingWidth, next.indent)
                    contents += ""
                }
                next.isTabIndented -> fail(TAB_INDENT, next.number)
                else -> break
            }
            index++
        }
        return foldBlock(contents, folded = header[0] == '>', chomping)
    }

    private fun foldBlock(contents: List<String>, folded: Boolean, chomping: Char?): String {
        val result = StringBuilder()
        var emptyLines = 0
        var hasContent = false
        var moreIndented = false
        for (content in contents) {
            if (content.isEmpty()) {
                emptyLines++
                continue
            }
            val breaks = if (hasContent) 1 + emptyLines else emptyLines
            if (!folded) {
                result.append("\n".repeat(breaks))
            } else if (content[0].isBlankChar) {
                moreIndented = true
                result.append("\n".repeat(breaks))
            } else if (moreIndented) {
                moreIndented = false
                result.append("\n".repeat(emptyLines + 1))
            } else if (emptyLines > 0) {
                result.append("\n".repeat(emptyLines))
            } else if (hasContent) {
                result.append(' ')
            }
            result.append(content)
            hasContent = true
            emptyLines = 0
        }
        when {
            chomping == '+' -> result.append("\n".repeat(if (hasContent) 1 + emptyLines else emptyLines))
            chomping == null && hasContent -> result.append('\n')
        }
        return result.toString()
    }

    /** 识别行首的 "key:"；不是键值对时返回 null。 */
    private fun matchKey(text: String, number: Int): KeyMatch? {
        val first = text.firstOrNull() ?: return null
        if (first == '"' || first == '\'') {
            val quoted = readQuoted(text, 0, number)
            val after = text.substring(quoted.end)
            if (!after.startsWith(':') || after.length > 1 && !after[1].isBlankChar) return null
            return KeyMatch(quoted.value, after.substring(1).trimBlanksStart())
        }
        if (first == '?') fail("complex keys (\"?\") are not supported", number)
        if (first in "[]{}&*!|>%@`#,") return null
        for (i in text.indices) {
            if (text[i] == '#' && i > 0 && text[i - 1].isBlankChar) return null
            if (text[i] == ':' && (i + 1 == text.length || text[i + 1].isBlankChar)) {
                val key = text.substring(0, i).trimBlanksEnd()
                return if (key.isEmpty()) null else KeyMatch(resolveKey(key, number), text.substring(i + 1).trimBlanksStart())
            }
        }
        return null
    }

    private fun resolveKey(raw: String, number: Int): String {
        if (!(resolvePlain(raw, number) as JsonPrimitive).isString) fail("key \"$raw\" must be a string; quote it", number)
        return raw
    }

    private fun commentStart(text: String): Int = (0 until text.length - 1).firstOrNull { text[it].isBlankChar && text[it + 1] == '#' } ?: -1

    private fun stripComment(text: String): String = commentStart(text).let { if (it < 0) text else text.substring(0, it) }.trimBlanksEnd()

    private fun expectOnlyComment(after: String, number: Int) {
        val rest = after.trimBlanksStart()
        if (rest.isNotEmpty() && !(rest.startsWith('#') && after[0].isBlankChar)) fail("unexpected text after the value", number)
    }

    private fun resolvePlain(text: String, number: Int): JsonElement {
        when (text) {
            "", "~", "null", "Null", "NULL" -> return JsonNull
            "true", "True", "TRUE" -> return JsonPrimitive(true)
            "false", "False", "FALSE" -> return JsonPrimitive(false)
        }
        val value: Double = when {
            numeric.matches(text) -> text.toDouble()
            octal.matches(text) -> text.drop(2).fold(0.0) { sum, digit -> sum * 8 + digit.digitToInt(8) }
            hexadecimal.matches(text) -> text.drop(2).fold(0.0) { sum, digit -> sum * 16 + digit.digitToInt(16) }
            specialFloat.matches(text) -> Double.NaN
            else -> return JsonPrimitive(text)
        }
        if (!value.isFinite()) fail("\"$text\" cannot be represented in JSON; quote it", number)
        return if (value % 1.0 == 0.0 && value in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    private fun readQuoted(text: String, start: Int, number: Int): Parsed<String> {
        val quote = text[start]
        val value = StringBuilder()
        var i = start + 1
        while (i < text.length) {
            val char = text[i]
            when {
                char == quote && quote == '\'' && text.getOrNull(i + 1) == '\'' -> {
                    value.append('\'')
                    i += 2
                }
                char == quote -> return Parsed(value.toString(), i + 1)
                char == '\\' && quote == '"' -> i += readEscape(text, i, number, value)
                else -> {
                    value.append(char)
                    i++
                }
            }
        }
        fail(UNCLOSED_QUOTE, number)
    }

    /** 返回消费的字符数。 */
    private fun readEscape(text: String, at: Int, number: Int, into: StringBuilder): Int {
        val code = text.getOrNull(at + 1) ?: fail(UNCLOSED_QUOTE, number)
        simpleEscapes[code]?.let {
            into.append(it)
            return 2
        }
        val width = when (code) {
            'x' -> 2
            'u' -> 4
            'U' -> 8
            else -> fail("unknown escape \"\\$code\"", number)
        }
        val hex = text.substring(at + 2, minOf(at + 2 + width, text.length))
        val point = hex.takeIf { it.length == width && it.all { c -> c.digitToIntOrNull(16) != null } }?.toLong(16)
        if (point == null || point > 0x10FFFF) fail("invalid escape \"\\$code$hex\"", number)
        if (point <= 0xFFFF) {
            into.append(point.toInt().toChar())
        } else {
            val offset = point.toInt() - 0x10000
            into.append((0xD800 + (offset shr 10)).toChar()).append((0xDC00 + (offset and 0x3FF)).toChar())
        }
        return 2 + width
    }

    private fun skipBlanks(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isBlankChar) i++
        return i
    }

    private fun readFlow(text: String, start: Int, number: Int, depth: Int): Parsed<JsonElement> {
        checkDepth(depth, number)
        val isList = text[start] == '['
        val close = if (isList) ']' else '}'
        val list = mutableListOf<JsonElement>()
        val map = LinkedHashMap<String, JsonElement>()
        var i = skipBlanks(text, start + 1)
        while (text.getOrNull(i) != close) {
            val item = if (isList) {
                readFlowValue(text, i, number, depth).also { list += it.value }
            } else {
                val key = readFlowKey(text, i, number)
                readFlowValue(text, key.end + 1, number, depth).also {
                    if (key.value in map) fail("duplicate key \"${key.value}\"", number)
                    map[key.value] = it.value
                }
            }
            i = skipBlanks(text, item.end)
            when (val char = text.getOrNull(i)) {
                ',' -> i = skipBlanks(text, i + 1)
                close -> break
                null -> fail(UNCLOSED_FLOW, number)
                else -> fail("unexpected \"$char\" in a flow collection", number)
            }
        }
        return Parsed(if (isList) JsonArray(list) else JsonObject(map), i + 1)
    }

    private fun readFlowKey(text: String, start: Int, number: Int): Parsed<String> {
        val i = skipBlanks(text, start)
        when (text.getOrNull(i)) {
            null -> fail(UNCLOSED_FLOW, number)
            '"', '\'' -> {
                val quoted = readQuoted(text, i, number)
                val colon = skipBlanks(text, quoted.end)
                if (text.getOrNull(colon) != ':') fail("expected \": \" after a key in a flow mapping", number)
                return Parsed(quoted.value, colon)
            }
            '[', '{' -> fail("complex keys (flow collections as keys) are not supported", number)
            else -> Unit
        }
        checkFlowPlainStart(text, i, number)
        val end = scanFlowPlain(text, i)
        val raw = text.substring(i, end).trimBlanksEnd()
        if (raw.isEmpty() || text.getOrNull(end) != ':' || text.getOrNull(end + 1)?.isBlankChar != true) {
            fail("expected \"key: value\" in a flow mapping", number)
        }
        return Parsed(resolveKey(raw, number), end)
    }

    private fun checkFlowPlainStart(text: String, at: Int, number: Int) {
        val char = text[at]
        if (char in "&*!") fail("anchors, aliases and tags are not supported", number)
        if (char in "|>%@`#" || char in "-?:" && (text.getOrNull(at + 1) ?: ' ') in FLOW_SEPARATORS) {
            fail("\"$char\" cannot start a plain value in a flow collection; quote it", number)
        }
    }

    private fun scanFlowPlain(text: String, start: Int): Int {
        var end = start
        while (end < text.length) {
            val char = text[end]
            if (char in ",[]{}") break
            if (char == '#' && end > 0 && text[end - 1].isBlankChar) break
            if (char == ':' && (text.getOrNull(end + 1) ?: ' ') in FLOW_SEPARATORS) break
            end++
        }
        return end
    }

    private fun readFlowValue(text: String, start: Int, number: Int, depth: Int): Parsed<JsonElement> {
        val i = skipBlanks(text, start)
        when (text.getOrNull(i)) {
            null -> fail(UNCLOSED_FLOW, number)
            '[', '{' -> return readFlow(text, i, number, depth + 1)
            '"', '\'' -> return readQuoted(text, i, number).let { Parsed(JsonPrimitive(it.value), it.end) }
            else -> Unit
        }
        checkFlowPlainStart(text, i, number)
        val end = scanFlowPlain(text, i)
        if (text.getOrNull(end) == ':') fail("mappings inside flow collections are not supported; quote the value", number)
        val raw = text.substring(i, end).trimBlanksEnd()
        if (raw.isEmpty()) fail("empty value in a flow collection", number)
        return Parsed(resolvePlain(raw, number), end)
    }

    private companion object {
        const val MAX_SAFE_INTEGER = 9007199254740991.0
        val numeric = Regex("[+-]?(?:\\.[0-9]+|[0-9]+(?:\\.[0-9]*)?)(?:[Ee][+-]?[0-9]+)?")
        val octal = Regex("0o[0-7]+")
        val hexadecimal = Regex("0x[0-9A-Fa-f]+")
        val specialFloat = Regex("[+-]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN)")
        val simpleEscapes = mapOf(
            '0' to '\u0000', 'a' to '\u0007', 'b' to '\b', 't' to '\t', '\t' to '\t', 'n' to '\n', 'v' to '\u000B',
            'f' to '\u000C', 'r' to '\r', 'e' to '\u001B', ' ' to ' ', '"' to '"', '/' to '/', '\\' to '\\',
            'N' to '\u0085', '_' to '\u00A0', 'L' to '\u2028', 'P' to '\u2029',
        )
    }
}
