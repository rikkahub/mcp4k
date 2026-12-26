package mcp4k.ext

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.auth.sha256
import mcp4k.client.CacheMode
import mcp4k.client.CacheScope
import mcp4k.client.Client
import mcp4k.protocol.RequestOptions
import mcp4k.types.BlobResourceContents
import mcp4k.types.ListResourcesResult
import mcp4k.types.LoggingLevel
import mcp4k.types.McpSdkException
import mcp4k.types.ProtocolEra
import mcp4k.types.ReadResourceResult
import mcp4k.types.Resource
import mcp4k.types.SdkErrorCode
import mcp4k.types.TextResourceContents
import mcp4k.util.EmptyJsonObject
import mcp4k.util.arrayOrNull
import mcp4k.util.decodeUtf8OrNull
import mcp4k.util.numberOrNull
import mcp4k.util.objectOrNull
import mcp4k.util.stringOrNull
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** 技能条目中列出的一个文件。 */
data class SkillFileEntry(
    val uri: String,
    /** 形如 `sha256:<64 位十六进制>`。 */
    val digest: String,
    val size: Long,
)

data class Skill(
    /** 技能的 SKILL.md 地址。 */
    val uri: String,
    val frontmatter: JsonObject,
    /** 技能包含的全部文件；null 表示内容由服务器动态生成，无法校验。 */
    val files: List<SkillFileEntry>?,
    val meta: JsonObject? = null,
) {
    val name: String get() = frontmatter["name"].stringOrNull.orEmpty()
    val description: String get() = frontmatter["description"].stringOrNull.orEmpty()
}

/** 不符合规范的条目。 */
data class InvalidSkillEntry(val index: Int, val uri: String?, val reason: String)

data class SkillListing(
    val skills: List<Skill>,
    /** 仅在 `skipInvalid` 时可能非空。 */
    val invalid: List<InvalidSkillEntry> = emptyList(),
    val nextCursor: String? = null,
    val ttl: Duration? = null,
    val cacheScope: CacheScope? = null,
)

class SkillFile internal constructor(
    val uri: String,
    val mimeType: String?,
    val bytes: ByteArray,
    /** 服务器以文本形式返回时，或文件为 SKILL.md 时非空。 */
    val text: String?,
    /** 内容是否与技能条目中的大小和摘要核对过；动态技能始终为 false。 */
    val verified: Boolean,
    /** 仅 SKILL.md。 */
    val frontmatter: JsonObject? = null,
    /** 仅 SKILL.md：去掉 frontmatter 后的正文。 */
    val body: String? = null,
)

enum class SkillVerificationReason { Unlisted, Size, Digest, Frontmatter }

/** 文件内容与技能条目不一致，不应使用。 */
class SkillVerificationException(
    val reason: SkillVerificationReason,
    val uri: String,
    message: String,
    val differences: List<String> = emptyList(),
    cause: Throwable? = null,
) : McpSdkException(SdkErrorCode.InvalidResult, message, cause = cause)

/**
 * 技能扩展（SEP-2640）：列出服务器提供的技能，并读取经过完整性校验的文件。
 *
 * @param skipInvalid 为 true 时跳过不合规的条目，否则 [list] 会抛出异常。
 * @param parseFrontmatter 自定义 YAML 解析器；内置解析器只支持常用子集。
 */
class SkillsClient(
    private val client: Client,
    private val skipInvalid: Boolean = false,
    private val parseFrontmatter: ((yaml: String) -> JsonObject)? = null,
) {
    private val settings: JsonObject? get() = client.serverCapabilities?.extensions?.get(ID)

    val isSupported: Boolean
        get() = settings != null && (!client.strictCapabilities || client.serverCapabilities?.resources != null)

    val supportsDirectoryRead: Boolean
        get() = isSupported && (settings?.get("directoryRead") as? JsonPrimitive)?.booleanOrNull == true

    /** 列出技能；不传 [cursor] 时自动取完所有页。 */
    suspend fun list(cursor: String? = null, options: RequestOptions = RequestOptions.Default): SkillListing {
        val method = "skills/list"
        if (!isSupported) {
            if (client.strictCapabilities) throw unsupported(method)
            client.log(LoggingLevel.Debug, "The server does not declare $ID; returning an empty list")
            return SkillListing(emptyList())
        }
        val page = if (cursor == null) {
            client.walkPages(method, EmptyJsonObject, "skills", options)
        } else {
            client.requestRaw(method, buildJsonObject { put("cursor", cursor) }, options)
        }
        val entries = page["skills"].arrayOrNull ?: throw invalidResult("$method returned no skills array")
        val (ttl, scope) = cacheFields(method, page)
        val (skills, invalid) = partition(entries)
        if (invalid.isNotEmpty() && !skipInvalid) {
            throw invalidResult("$method returned invalid entries:\n" + invalid.joinToString("\n") { "#${it.index} ${it.uri.orEmpty()}: ${it.reason}" })
        }
        return SkillListing(skills, invalid, page["nextCursor"].stringOrNull, ttl, scope)
    }

    suspend fun get(uri: String, options: RequestOptions = RequestOptions.Default): Skill {
        val method = "skills/get"
        if (!isSupported) throw unsupported(method)
        val result = client.requestRaw(method, buildJsonObject { put("uri", uri) }, options)
        cacheFields(method, result)
        val checked = checkEntry(result["skill"])
        val skill = checked.skill
        if (skill == null || checked.problems.isNotEmpty()) {
            throw invalidResult("$method returned an invalid entry for $uri: ${checked.problems.joinToString("; ")}")
        }
        if (canonicalUri(skill.uri) != canonicalUri(uri)) throw invalidResult("$method for $uri returned ${skill.uri}")
        return skill
    }

    /**
     * 读取技能中的文件并核对大小、摘要；SKILL.md 还会核对 frontmatter。
     *
     * @param reference 相对技能目录的路径或完整 URI，默认为 SKILL.md。
     */
    suspend fun read(
        skill: Skill,
        reference: String = "SKILL.md",
        options: RequestOptions = RequestOptions.Default,
        cacheMode: CacheMode = CacheMode.Use,
    ): SkillFile {
        if (!isSupported) throw unsupported("resources/read")
        val problems = skill.problems()
        require(problems.isEmpty()) { "${skill.uri} is not a valid skill entry: ${problems.joinToString("; ")}" }
        val target = resolveTarget(skill, reference)
        val (result, cached) = client.readResourceTracked(target.uri, options, cacheMode)
        return try {
            verify(skill, target, result)
        } catch (e: SkillVerificationException) {
            // 缓存可能早于技能的更新
            if (!cached) throw e
            verify(skill, target, client.readResource(target.uri, options, CacheMode.Refresh))
        }
    }

    /** 列出目录内容，仅在 [supportsDirectoryRead] 时可用。 */
    suspend fun readDirectory(uri: String, options: RequestOptions = RequestOptions.Default): List<Resource> {
        val method = "resources/directory/read"
        if (!supportsDirectoryRead) throw unsupported(method)
        val page = client.walkPages(method, buildJsonObject { put("uri", uri) }, "resources", options)
        cacheFields(method, page)
        return client.decode(method, page, ListResourcesResult.serializer()).resources
    }

    private class Target(val uri: String, val root: String, val key: String, val listed: SkillFileEntry?, val isManifest: Boolean)

    private fun resolveTarget(skill: Skill, reference: String): Target {
        val root = checkNotNull(skillRootUri(skill.uri))
        val uri = resolveSkillRef(root, reference)
            ?: throw SkillVerificationException(SkillVerificationReason.Unlisted, reference, "$reference is not a URI reference")
        val key = skillFileKey(root, uri) ?: uri
        val isManifest = key == skillFileKey(root, skill.uri)
        val listed = skill.files?.find { skillFileKey(root, it.uri) == key }
        val belongs = if (skill.files == null) isManifest || isWithin(root, key) else listed != null
        if (!belongs) throw SkillVerificationException(SkillVerificationReason.Unlisted, uri, "$uri is not a file of the skill ${skill.uri}")
        return Target(listed?.uri ?: uri, root, key, listed, isManifest)
    }

    private suspend fun verify(skill: Skill, target: Target, result: ReadResourceResult): SkillFile {
        val uri = target.uri
        val content = result.contents.find { (skillFileKey(target.root, it.uri) ?: it.uri) == target.key }
            ?: throw invalidResult("resources/read returned no contents for $uri")
        val bytes = when (content) {
            is TextResourceContents -> content.text.encodeToByteArray()
            is BlobResourceContents -> decodeBlob(uri, content.blob)
        }
        target.listed?.let { listed ->
            if (bytes.size.toLong() != listed.size) {
                throw SkillVerificationException(
                    SkillVerificationReason.Size, uri, "$uri is ${bytes.size} bytes; the skill entry lists ${listed.size}",
                )
            }
            val digest = "sha256:" + sha256(bytes).toHexString()
            if (digest != listed.digest) {
                throw SkillVerificationException(
                    SkillVerificationReason.Digest, uri, "$uri has digest $digest; the skill entry lists ${listed.digest}",
                )
            }
        }
        val text = (content as? TextResourceContents)?.text
        val verified = target.listed != null
        if (!target.isManifest) return SkillFile(uri, content.mimeType, bytes, text, verified)

        val markdown = text ?: bytes.decodeUtf8OrNull()
            ?: throw SkillVerificationException(SkillVerificationReason.Frontmatter, uri, "$uri is not valid UTF-8")
        val (frontmatter, body) = parse(uri, markdown)
        val differences = differences(skill.frontmatter, frontmatter)
        if (differences.isNotEmpty()) {
            throw SkillVerificationException(
                SkillVerificationReason.Frontmatter, uri,
                "the frontmatter of $uri differs from the skill entry: ${differences.joinToString("; ")}", differences,
            )
        }
        return SkillFile(uri, content.mimeType, bytes, markdown, verified, frontmatter, body)
    }

    private fun decodeBlob(uri: String, blob: String): ByteArray = try {
        Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(blob.filterNot { it.isWhitespace() })
    } catch (e: IllegalArgumentException) {
        throw invalidResult("resources/read returned an invalid base64 blob for $uri", e)
    }

    private fun parse(uri: String, markdown: String): Pair<JsonObject, String> = try {
        val parts = splitFrontmatter(markdown)
        val frontmatter = parseFrontmatter?.invoke(parts.yaml) ?: parseFrontmatter(parts.yaml, firstLine = 2)
        frontmatter to parts.body
    } catch (e: Exception) {
        throw SkillVerificationException(
            SkillVerificationReason.Frontmatter, uri, "the frontmatter of $uri cannot be read: ${e.message}", cause = e,
        )
    }

    /** 2026-07-28 起这两个字段是必填的。 */
    private fun cacheFields(method: String, result: JsonObject): Pair<Duration?, CacheScope?> {
        val ttl = result["ttlMs"].numberOrNull?.takeIf { it >= 0 }?.milliseconds
        val scope = when (result["cacheScope"].stringOrNull) {
            "public" -> CacheScope.Public
            "private" -> CacheScope.Private
            else -> null
        }
        if (client.protocolEra == ProtocolEra.Modern && (ttl == null || scope == null)) {
            throw invalidResult("$method returned missing or invalid ttlMs or cacheScope")
        }
        return ttl to scope
    }

    private fun invalidResult(message: String, cause: Throwable? = null) = McpSdkException(SdkErrorCode.InvalidResult, message, cause = cause)

    private fun unsupported(method: String) =
        McpSdkException(SdkErrorCode.CapabilityNotSupported, "The server does not support $method of the $ID extension")

    companion object {
        const val ID: String = "io.modelcontextprotocol/skills"
    }
}

private class CheckedEntry(val uri: String?, val skill: Skill?, val problems: List<String>)

private val digestPattern = Regex("sha256:[0-9a-f]{64}")
private val namePattern = Regex("[0-9a-z]+(?:-[0-9a-z]+)*")

private fun checkEntry(value: JsonElement?): CheckedEntry {
    val entry = value.objectOrNull ?: return CheckedEntry(null, null, listOf("(entry): expected an object"))
    val problems = mutableListOf<String>()
    val uri = entry["uri"].stringOrNull
    if (uri == null) problems += "uri: expected a string"
    val frontmatter = entry["frontmatter"].objectOrNull
    if (frontmatter?.get("name").stringOrNull == null || frontmatter?.get("description").stringOrNull == null) {
        problems += "frontmatter: expected an object with string name and description"
    }
    val resources = entry["resources"]
    val files = resources.arrayOrNull?.mapIndexedNotNull { index, item ->
        val file = item.objectOrNull
        val fileUri = file?.get("uri").stringOrNull
        val digest = file?.get("digest").stringOrNull?.takeIf(digestPattern::matches)
        val size = file?.get("size").numberOrNull?.takeIf { it >= 0 && it % 1.0 == 0.0 }?.toLong()
        if (fileUri == null || digest == null || size == null) {
            problems += "resources.$index: expected uri, a sha256 digest and a size"
            null
        } else {
            SkillFileEntry(fileUri, digest, size)
        }
    }
    if (files == null && resources.stringOrNull != "dynamic") problems += "resources: expected an array or \"dynamic\""
    if (entry["_meta"] != null && entry["_meta"].objectOrNull == null) problems += "_meta: expected an object"
    if (problems.isNotEmpty()) return CheckedEntry(uri, null, problems)
    val skill = Skill(uri!!, frontmatter!!, files, entry["_meta"].objectOrNull)
    return CheckedEntry(uri, skill, skill.problems())
}

private fun partition(values: JsonArray): Pair<List<Skill>, List<InvalidSkillEntry>> {
    val checked = values.map(::checkEntry)
    fun keyOf(entry: CheckedEntry) = entry.uri?.let { canonicalUri(it) ?: it }
    val counts = checked.mapNotNull(::keyOf).groupingBy { it }.eachCount()
    val skills = mutableListOf<Skill>()
    val invalid = mutableListOf<InvalidSkillEntry>()
    checked.forEachIndexed { index, entry ->
        val repeated = (counts[keyOf(entry)] ?: 0) > 1
        val problems = if (repeated) entry.problems + "the same uri is listed more than once" else entry.problems
        if (entry.skill != null && problems.isEmpty()) skills += entry.skill else invalid += InvalidSkillEntry(index, entry.uri, problems.joinToString("; "))
    }
    return skills to invalid
}

private fun String.codePointCount() = length - indices.count { this[it].isLowSurrogate() && it > 0 && this[it - 1].isHighSurrogate() }

private fun Skill.problems(): List<String> = buildList {
    val root = skillRootUri(uri)
    if (root == null) {
        add("uri \"$uri\" must be a URI ending in /SKILL.md inside a named directory")
        return@buildList
    }
    if (name.length > 64 || !namePattern.matches(name)) {
        add("frontmatter name \"$name\" must be 1-64 lowercase letters, digits and single hyphens")
    } else if (lastSegmentOf(root) != name) {
        add("frontmatter name \"$name\" must match the last path segment \"${lastSegmentOf(root)}\"")
    }
    if (description.isEmpty() || description.codePointCount() > 1024) add("frontmatter description must be 1-1024 characters")
    frontmatter["compatibility"]?.let {
        val text = it.stringOrNull
        if (text.isNullOrEmpty() || text.codePointCount() > 500) add("frontmatter compatibility must be a string of 1-500 characters")
    }
    frontmatter["metadata"]?.let { metadata ->
        if (metadata.objectOrNull?.values?.all { it.stringOrNull != null } != true) add("frontmatter metadata must map strings to strings")
    }
    if (files == null) return@buildList

    val self = canonicalUri(uri)
    val seen = mutableSetOf<String>()
    var hasSelf = false
    for (file in files) {
        val canonical = canonicalUri(file.uri)
        if (canonical == null) {
            add("resource \"${file.uri}\" is not a valid URI")
            continue
        }
        if ('#' in canonical || '?' in canonical) {
            add("resource \"${file.uri}\" must not have a query or fragment")
            continue
        }
        if (!seen.add(skillFileKey(root, canonical) ?: canonical)) add("resource \"${file.uri}\" is listed more than once")
        if (canonical == self) hasSelf = true else if (!isWithin(root, file.uri)) add("resource \"${file.uri}\" is outside the skill directory $root")
    }
    if (!hasSelf) add("resources must include $uri")
}

private fun differences(entry: JsonElement?, parsed: JsonElement?, path: String = ""): List<String> {
    if (entry is JsonArray && parsed is JsonArray) {
        if (entry.size != parsed.size) return listOf("${path.ifEmpty { "(frontmatter)" }}: the entry has ${entry.size} items, SKILL.md has ${parsed.size}")
        return entry.indices.flatMap { differences(entry[it], parsed[it], "$path[$it]") }
    }
    if (entry is JsonObject && parsed is JsonObject) {
        return (entry.keys + parsed.keys).sorted().flatMap { differences(entry[it], parsed[it], if (path.isEmpty()) it else "$path.$it") }
    }
    // 数字按值比较：JSON 的 1.0 与 YAML 的 1 相同
    val same = entry == parsed || entry.numberOrNull != null && entry.numberOrNull == parsed.numberOrNull
    return if (same) emptyList() else listOf("${path.ifEmpty { "(frontmatter)" }}: the entry has ${entry ?: "nothing"}, SKILL.md has ${parsed ?: "nothing"}")
}
