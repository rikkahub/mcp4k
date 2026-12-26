package mcp4k.conformance

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mcp4k.auth.AuthProvider
import mcp4k.auth.ClientCredentialsProvider
import mcp4k.auth.CrossAppAccessProvider
import mcp4k.auth.DpopSession
import mcp4k.auth.OAuthClientInformation
import mcp4k.auth.PrivateKeyJwtProvider
import mcp4k.auth.SigningKey
import mcp4k.auth.UnauthorizedException
import mcp4k.auth.requestJwtAuthorizationGrant
import mcp4k.client.Client
import mcp4k.client.ClientOptions
import mcp4k.client.VersionNegotiationMode
import mcp4k.client.VersionNegotiationOptions
import mcp4k.ext.SkillVerificationException
import mcp4k.ext.SkillsClient
import mcp4k.transport.StreamableHttpClientTransport
import mcp4k.transport.StreamableHttpOptions
import mcp4k.types.ClientCapabilities
import mcp4k.types.ElicitAction
import mcp4k.types.ElicitResult
import mcp4k.types.ElicitationCapability
import mcp4k.types.Implementation
import mcp4k.types.RootsCapability
import mcp4k.types.SamplingCapability
import kotlin.system.exitProcess

private const val CLIENT_METADATA_URL = "https://conformance-test.local/client-metadata.json"

private val http = HttpClient(CIO)
private val browser = HttpClient(CIO) { followRedirects = false }
private val modernRun = System.getenv("MCP_CONFORMANCE_PROTOCOL_VERSION") == "2026-07-28"
private val context: JsonObject by lazy {
    System.getenv("MCP_CONFORMANCE_CONTEXT")?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
}

private fun contextValue(key: String) = context.getValue(key).jsonPrimitive.content

private fun newClient(auto: Boolean = modernRun, capabilities: ClientCapabilities = ClientCapabilities()) = Client(
    Implementation("test-client", "1.0.0"),
    ClientOptions(
        capabilities = capabilities,
        versionNegotiation = VersionNegotiationOptions(if (auto) VersionNegotiationMode.Auto else VersionNegotiationMode.Legacy),
    ),
)

private fun transport(url: String, auth: AuthProvider? = null) =
    StreamableHttpClientTransport(url, http, StreamableHttpOptions(authProvider = auth))

private suspend fun connect(url: String, client: Client = newClient(), auth: AuthProvider? = null): Client {
    client.connect(transport(url, auth))
    return client
}

private suspend fun connectWithLocalDiscover(url: String, client: Client = newClient(auto = true)): Client {
    client.connect(LocalDiscoverTransport(transport(url)))
    return client
}

// ---- 基础 ----

private suspend fun listOnly(url: String) {
    val client = connect(url)
    client.listTools()
    client.close()
}

private suspend fun callAddNumbers(url: String) {
    val client = connect(url)
    if (client.listTools().tools.any { it.name == "add_numbers" }) {
        client.callTool("add_numbers", buildJsonObject { put("a", 5); put("b", 3) })
    }
    client.close()
}

private suspend fun requestMetadata(url: String) {
    val capabilities = ClientCapabilities(
        roots = RootsCapability(listChanged = true), sampling = SamplingCapability(), elicitation = ElicitationCapability(),
    )
    connect(url, newClient(auto = true, capabilities)).close()
}

private suspend fun elicitationDefaults(url: String) {
    val capabilities = ClientCapabilities(elicitation = ElicitationCapability(ElicitationCapability.Form(applyDefaults = true)))
    val client = newClient(capabilities = capabilities)
    client.setElicitationHandler { _, _ -> ElicitResult(ElicitAction.Accept, JsonObject(emptyMap())) }
    connect(url, client)
    client.listTools()
    client.callTool("test_client_elicitation_defaults")
    client.close()
}

private suspend fun sseRetry(url: String) {
    val client = connect(url)
    client.listTools()
    client.callTool("test_reconnection")
    client.close()
}

private suspend fun echoSchema(url: String) {
    val client = connect(url)
    val tool = client.listTools().tools.first { it.name == "json_schema_2020_12_tool" }
    client.callTool("json_schema_echo", buildJsonObject { put("schema", tool.inputSchema) })
    client.close()
}

// ---- 2026-07-28 ----

private suspend fun standardHeaders(url: String) {
    val client = connectWithLocalDiscover(url)
    client.listTools().tools.firstOrNull()?.let { client.callTool(it.name) }
    client.listResources().resources.firstOrNull()?.let { client.readResource(it.uri) }
    client.listPrompts().prompts.firstOrNull()?.let { client.getPrompt(it.name) }
    client.close()
}

private suspend fun customHeaders(url: String) {
    val client = connectWithLocalDiscover(url)
    client.listTools()
    for (call in context["toolCalls"]?.jsonArray.orEmpty()) {
        client.callTool(call.jsonObject.getValue("name").jsonPrimitive.content, call.jsonObject["arguments"]?.jsonObject)
    }
    client.close()
}

private suspend fun invalidToolHeaders(url: String) {
    val client = connectWithLocalDiscover(url)
    for (tool in client.listTools().tools) client.callTool(tool.name, buildJsonObject { put("region", "us-west1") })
    client.close()
}

private suspend fun multiRoundTrip(url: String) {
    val client = newClient(auto = true, ClientCapabilities(elicitation = ElicitationCapability()))
    client.setElicitationHandler { _, _ -> ElicitResult(ElicitAction.Accept, buildJsonObject { put("confirmed", true) }) }
    connectWithLocalDiscover(url, client)
    client.callTool("test_mrtr_echo_state")
    client.callTool("test_mrtr_no_state")
    client.callTool("test_mrtr_unrelated")
    try {
        client.callTool("test_mrtr_no_result_type")
    } catch (e: Exception) {
        println("Rejected as expected: ${e.message}")
    }
    client.close()
}

// ---- 技能扩展 ----

/** 像真实宿主那样加载技能：先读 SKILL.md，校验通过后才读其余文件。 */
private suspend fun loadSkills(url: String) {
    val client = connect(url)
    val skills = SkillsClient(client)
    for (skill in skills.list().skills) {
        try {
            skills.read(skill)
        } catch (e: SkillVerificationException) {
            println("Not loading ${skill.uri}: ${e.message}")
            continue
        }
        for (file in skill.files.orEmpty()) if (file.uri != skill.uri) skills.read(skill, file.uri)
    }
    client.close()
}

private suspend fun listSkills(url: String) {
    val client = connect(url)
    SkillsClient(client).list()
    client.close()
}

// ---- 授权 ----

private suspend fun authorizationCode(url: String, provider: TestOAuthProvider, auto: Boolean = true) {
    var active = transport(url, provider)

    /** 完成一次浏览器授权后重试；仍需授权则视为失败。 */
    suspend fun <T> authorized(block: suspend () -> T): T = try {
        block()
    } catch (e: UnauthorizedException) {
        active.finishAuth(provider.takeCallback() ?: throw e)
        block()
    }

    val client = newClient(auto)
    var first = true
    authorized {
        // 失败的传输不能复用
        val target = if (first) active else transport(url, provider)
        first = false
        client.connect(target)
        active = target
    }
    authorized { client.listTools() }
    authorized { client.callTool("test-tool") }
    client.close()
}

private suspend fun machineAuth(url: String, provider: AuthProvider) {
    val client = connect(url, auth = provider)
    client.listTools()
    client.close()
}

private suspend fun crossAppAccess(url: String) = machineAuth(
    url,
    CrossAppAccessProvider(contextValue("client_id"), contextValue("client_secret")) { request ->
        requestJwtAuthorizationGrant(
            tokenEndpoint = contextValue("idp_token_endpoint"),
            audience = request.authorizationServerUrl,
            resource = request.resourceUrl,
            idToken = contextValue("idp_id_token"),
            clientId = contextValue("idp_client_id"),
            httpClient = request.httpClient,
        ).assertion
    },
)

private suspend fun run(scenario: String, url: String): Unit = when (scenario) {
    "initialize", "json-schema-ref-no-deref" -> listOnly(url)
    "tools_call" -> callAddNumbers(url)
    "request-metadata" -> requestMetadata(url)
    "elicitation-sep1034-client-defaults" -> elicitationDefaults(url)
    "sse-retry" -> sseRetry(url)
    "json-schema-2020-12-preservation" -> echoSchema(url)
    "http-standard-headers" -> standardHeaders(url)
    "http-custom-headers" -> customHeaders(url)
    "http-invalid-tool-headers" -> invalidToolHeaders(url)
    "sep-2322-client-request-state" -> multiRoundTrip(url)
    "sep-2640-client-verify-digest", "sep-2640-client-verify-size", "sep-2640-client-verify-frontmatter" -> loadSkills(url)
    "sep-2640-client-no-prefetch" -> listSkills(url)
    "auth/client-credentials-basic" ->
        machineAuth(url, ClientCredentialsProvider(contextValue("client_id"), contextValue("client_secret")))
    "auth/client-credentials-jwt" -> machineAuth(
        url,
        PrivateKeyJwtProvider(
            contextValue("client_id"),
            SigningKey.Pem(contextValue("private_key_pem")),
            (context["signing_algorithm"] as? JsonPrimitive)?.content ?: "ES256",
        ),
    )
    "auth/enterprise-managed-authorization" -> crossAppAccess(url)
    "auth/pre-registration" -> authorizationCode(
        url,
        TestOAuthProvider(
            browser, "conformance-pre-registration",
            client = OAuthClientInformation(contextValue("client_id"), contextValue("client_secret")),
        ),
        auto = modernRun,
    )
    "auth/dpop", "auth/dpop-nonce" ->
        authorizationCode(url, TestOAuthProvider(browser, "test-dpop-client", CLIENT_METADATA_URL, dpop = DpopSession.create()))
    "auth/wif-jwt-bearer" -> throw UnsupportedOperationException("Workload identity federation is not implemented")
    else -> {
        require(scenario.startsWith("auth/")) { "Unknown scenario: $scenario" }
        authorizationCode(url, TestOAuthProvider(browser, "test-auth-client", CLIENT_METADATA_URL))
    }
}

/** 由官方一致性套件启动：场景名来自环境变量，最后一个参数是服务器地址。 */
fun main(args: Array<String>) {
    val scenario = System.getenv("MCP_CONFORMANCE_SCENARIO") ?: error("MCP_CONFORMANCE_SCENARIO is not set")
    try {
        runBlocking { run(scenario, args.last()) }
    } catch (e: Exception) {
        e.printStackTrace()
        exitProcess(1)
    }
    exitProcess(0)
}
