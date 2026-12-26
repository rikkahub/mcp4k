package mcp4k

import kotlinx.coroutines.test.runTest
import mcp4k.ext.FrontmatterException
import mcp4k.ext.isWithin
import mcp4k.ext.parseFrontmatter
import mcp4k.ext.resolveSkillRef
import mcp4k.ext.skillFileKey
import mcp4k.ext.skillRootUri
import mcp4k.ext.splitFrontmatter
import mcp4k.protocol.ParamHeaderScan
import mcp4k.protocol.ParamHeaders
import mcp4k.transport.SseEvent
import mcp4k.transport.SseParser
import mcp4k.util.GenericUri
import mcp4k.util.UriTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParsingTest {
    @Test
    fun sseSurvivesArbitraryChunking() = runTest {
        val source = "\uFEFF: hi\r\nid: 1\r\ndata: 你好\r\ndata: 世界\r\n\r\nretry: 50\nevent: x\rdata:y\r\rid: 2\n\ndata: lost"
        val expected = listOf(SseEvent(null, "你好\n世界", "1"), SseEvent("x", "y", null), SseEvent(null, "", "2"))
        val bytes = source.encodeToByteArray()
        for (size in 1..bytes.size) {
            val events = mutableListOf<SseEvent>()
            var retry = 0L
            val parser = SseParser({ retry = it }) { events += it }
            for (chunk in bytes.toList().chunked(size)) parser.feed(chunk.toByteArray(), chunk.size)
            assertEquals(expected, events, "chunk size $size")
            assertEquals(50, retry)
        }
    }

    @Test
    fun uriTemplateExpands() {
        fun expand(template: String, vararg values: Pair<String, Any>) = UriTemplate(template).expand(mapOf(*values))
        assertEquals("/users/a%20b", expand("/users/{id}", "id" to "a b"))
        assertEquals("/a/b?q=1&r=2", expand("{+path}{?q,r}", "path" to "/a/b", "q" to "1", "r" to "2"))
        assertEquals("/a/b", expand("{/parts*}", "parts" to listOf("a", "b")))
        assertEquals("x", expand("x{?missing}"))
        assertEquals("?a=1&b=2", expand("{?a}{&b}", "a" to "1", "b" to "2"))
        assertFailsWith<IllegalArgumentException> { UriTemplate("{open") }
    }

    @Test
    fun uriTemplateMatches() {
        assertEquals(mapOf<String, Any>("a" to "1", "b" to "2"), UriTemplate("x://{a}/{b}").match("x://1/2"))
        assertEquals(mapOf<String, Any>("q" to "v"), UriTemplate("/s{?q}").match("/s?q=v"))
        assertEquals(mapOf<String, Any>("p" to "a/b"), UriTemplate("f:///{+p}").match("f:///a/b"))
        assertNull(UriTemplate("/a.b/{x}").match("/aXb/1"))
        assertNull(UriTemplate("/{x}").match("/1/2"))
    }

    @Test
    fun paramHeadersMirrorArguments() {
        val schema = json(
            """{"type":"object","properties":{"r":{"type":"string","x-mcp-header":"Region"},
            "o":{"type":"object","properties":{"n":{"type":"integer","x-mcp-header":"N"}}}}}""",
        )
        val scan = assertIs<ParamHeaderScan.Valid>(ParamHeaders.scan(schema))
        assertEquals(
            mapOf("Mcp-Param-Region" to "=?base64?5Lit?=", "Mcp-Param-N" to "3"),
            ParamHeaders.build(scan.declarations, json("""{"r":"中","o":{"n":3.0}}""")),
        )
        for (method in listOf("tools/call", "events/poll", "events/stream", "events/subscribe", "events/unsubscribe")) {
            assertEquals("n", ParamHeaders.mcpName(method, json("""{"name":"n"}""")), method)
        }
        assertNull(ParamHeaders.mcpName("events/list", json("""{"name":"n"}""")))
        assertIs<ParamHeaderScan.Invalid>(ParamHeaders.scan(json("""{"items":{"type":"string","x-mcp-header":"A"}}""")))
        assertIs<ParamHeaderScan.Invalid>(ParamHeaders.scan(json("""{"properties":{"a":{"type":"number","x-mcp-header":"A"}}}""")))
    }

    @Test
    fun genericUriNormalizes() {
        fun canonical(text: String) = GenericUri.parse(text)?.toString()
        assertEquals("skill://Name/SKILL.md", canonical("SKILL://Name/./x/../SKILL.md"))
        assertEquals("https://example.com/a%20b", canonical("HTTPS://Example.com:443/a b"))
        assertEquals("https://example.com/", canonical("https://example.com"))
        assertEquals("https://example.com/b", canonical("https:\\\\example.com\\a\\%2e%2E\\b"))
        assertEquals("urn:a:b", canonical("urn:a:b"))
        assertNull(canonical("not a uri"))
        assertNull(canonical("https://"))
        fun resolve(reference: String) = GenericUri.parse("skill://n/d/")!!.resolve(reference)?.toString()
        assertEquals("skill://n/d/a/b.md", resolve("a/b.md"))
        assertEquals("skill://n/x", resolve("/x"))
        assertEquals("skill://n/up", resolve("../up"))
        assertEquals("other:x", resolve("other:x"))
    }

    @Test
    fun skillPathsCannotEscape() {
        val root = skillRootUri("skill://demo/SKILL.md")!!
        assertEquals("skill://demo", root)
        assertNull(skillRootUri("skill://demo/README.md"))
        assertTrue(isWithin(root, "skill://demo/a/b"))
        for (bad in listOf("skill://other/a", "skill://demo/a/../../../x/%2E%2E%2Fy", "skill://demo/a%2F..%2Fb", "skill://demo/a//b", "skill://demo2/a")) {
            assertFalse(isWithin(root, bad), bad)
        }
        assertEquals(skillFileKey(root, "skill://demo/%61.md"), skillFileKey(root, "skill://demo/a.md"))
        assertEquals("skill://demo/a.md", resolveSkillRef(root, "x/../a.md#frag"))
    }

    @Test
    fun frontmatterParsesSupportedYaml() {
        val yaml = """
            # comment
            name: demo   # trailing
            description: >-
              folded
              text

              second
            quoted: "tab\t\u00e9 \"q\""
            single: 'it''s'
            url: http://example.com
            count: 0x1F
            ratio: 1.5
            yes: true
            nothing:
            flow: [1, "two", {a: b}]
            list:
            - x
            - k: v
              l: w
            nested:
              deep: value
                continued
            literal: |
              a
                b
        """.trimIndent()
        assertEquals(
            json(
                """{"name":"demo","description":"folded text\nsecond","quoted":"tab\té \"q\"","single":"it's",
                "url":"http://example.com","count":31,"ratio":1.5,"yes":true,"nothing":null,"flow":[1,"two",{"a":"b"}],
                "list":["x",{"k":"v","l":"w"}],"nested":{"deep":"value continued"},"literal":"a\n  b\n"}""",
            ),
            parseFrontmatter(yaml),
        )
    }

    @Test
    fun frontmatterRejectsWhatItCannotRepresent() {
        val invalid = listOf("a: &x 1", "a: *x", "a: !t 1", "a: b: c", "a: 1\na: 2", "- x", "a: \"open", "a: [1", "a: .inf", "\ta: 1", "1: x", "a: |2\n  x")
        for (yaml in invalid) assertFailsWith<FrontmatterException>(yaml) { parseFrontmatter(yaml) }
        assertEquals(3, assertFailsWith<FrontmatterException> { parseFrontmatter("a: 1\nb", firstLine = 2) }.line)
    }

    @Test
    fun splitsMarkdown() {
        val parts = splitFrontmatter("\uFEFF---\r\nname: x\r\n---  \r\nbody\r\n")
        assertEquals("name: x\n", parts.yaml)
        assertEquals("body\n", parts.body)
        assertFailsWith<FrontmatterException> { splitFrontmatter("# no") }
        assertFailsWith<FrontmatterException> { splitFrontmatter("---\nname: x\n") }
    }
}
