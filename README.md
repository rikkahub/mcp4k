# mcp4k

[![JitPack](https://jitpack.io/v/rikkahub/mcp4k.svg)](https://jitpack.io/#rikkahub/mcp4k)
[![License](https://img.shields.io/github/license/rikkahub/mcp4k)](LICENSE)

[Model Context Protocol](https://modelcontextprotocol.io) 的 Kotlin Multiplatform **客户端**，能力对齐官方 TypeScript SDK（`@modelcontextprotocol/client` 2.6）。

- 平台：JVM、Android、iOS（arm64 真机与模拟器）
- 协议：`2024-10-07` 至 `2025-11-25`（`initialize` 握手），以及 `2026-07-28`（`server/discover`）
- 传输：Streamable HTTP、旧版 HTTP+SSE、stdio（仅 JVM）、进程内
- 授权：OAuth 2.1 授权码 + PKCE、动态注册、客户端 ID 元数据文档、`client_credentials`、`private_key_jwt`、Cross-App Access、DPoP
- 扩展：Tasks、Skills、Events（轮询、推送、webhook）、MCP Apps，用法见 [EXT.md](EXT.md)

## 安装

通过 [JitPack](https://jitpack.io/#rikkahub/mcp4k) 发布，字节码目标为 JVM 17，Android 最低 API 24。把 `<version>` 换成上方 Badge 显示的最新版本：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// build.gradle.kts
dependencies {
    implementation("com.github.rikkahub.mcp4k:mcp4k:<version>")
}
```

## 快速开始

`HttpClient` 由应用提供并负责关闭，需自带引擎（如 CIO、OkHttp、Darwin）：

```kotlin
val http = HttpClient(CIO)
val client = Client(
    Implementation("my-app", "1.0.0"),
    ClientOptions(versionNegotiation = VersionNegotiationOptions(VersionNegotiationMode.Auto)),
)
client.connect(StreamableHttpClientTransport("https://example.com/mcp", http))

val tools = client.listTools().tools
val result = client.callTool("add", buildJsonObject { put("a", 1); put("b", 2) })
client.close()
```

版本协商方式默认是 `Legacy`，与 TypeScript SDK 一致；`Auto` 先探测新协议，不支持时回退。

本地服务器（JVM）：

```kotlin
client.connect(StdioClientTransport(StdioServerParameters("npx", listOf("-y", "some-mcp-server"))))
```

子进程默认只继承 `PATH`、`HOME` 等少数环境变量，其余需要通过 `env` 显式传入。

## 处理服务器的请求

先在 `ClientCapabilities` 中声明能力，再注册处理器。两代协议使用同一套处理器：

```kotlin
val client = Client(
    Implementation("my-app", "1.0.0"),
    ClientOptions(ClientCapabilities(elicitation = ElicitationCapability())),
)
client.setElicitationHandler { request, _ ->
    println(request.message)
    ElicitResult(ElicitAction.Decline)
}
```

## 超时、取消与进度

取消调用所在的协程即可取消请求，SDK 会通知服务器。

```kotlin
client.callTool(
    "slow",
    options = RequestOptions(timeout = 2.minutes, resetTimeoutOnProgress = true, onProgress = { println(it.progress) }),
)
```

## 授权

静态令牌：

```kotlin
val transport = StreamableHttpClientTransport(url, http, StreamableHttpOptions(authProvider = { "token" }))
```

需要用户登录时实现 `OAuthClientProvider`（负责存储与打开浏览器）。首次连接会抛出 `UnauthorizedException`，拿到回跳地址后继续：

```kotlin
val options = StreamableHttpOptions(authProvider = provider)
val transport = StreamableHttpClientTransport(url, http, options)
try {
    client.connect(transport)
} catch (e: UnauthorizedException) {
    val callbackUrl = waitForBrowserCallback() // 应用自行比对 state
    transport.finishAuth(callbackUrl)
    client.connect(StreamableHttpClientTransport(url, http, options))
}
```

服务之间的调用可直接使用 `ClientCredentialsProvider`、`PrivateKeyJwtProvider` 或 `CrossAppAccessProvider`。建议填写 `expectedIssuer`，否则由 MCP 服务器决定把凭据发给哪个授权服务器。

## 扩展

```kotlin
val tasks = TasksExtension()
val events = EventsExtension()
val client = Client(Implementation("my-app", "1.0.0"), ClientOptions(extensions = listOf(tasks, events)))

// 工具可能立即返回，也可能转为后台任务
when (val outcome = tasks.callTool("build")) {
    is CallToolOutcome.Result -> println(outcome.result)
    is CallToolOutcome.Started -> println(tasks.waitFor(outcome.task.taskId).toolResult())
}

// 断线会自动恢复；cursor 可持久化，下次从该处继续
val subscription = events.subscribe(EventSubscribeOptions("order.created"))
subscription.events.collect { println(it.data) }

// 文件的大小、摘要与 frontmatter 都会核对，不一致时抛出 SkillVerificationException
val skills = SkillsClient(client)
for (skill in skills.list().skills) println(skills.read(skill).body)
```

## 与 TypeScript SDK 的差异

- 选项 `headers` 只发给 MCP 服务器，不会发给授权服务器。
- 收到 401 时会重新获取授权元数据，服务器更换授权服务器后无需应用手动清理缓存。
- 响应流中断且无法恢复时请求立即失败，不会一直等到超时。
- 没有 fetch 中间件：日志等需求用 Ktor 插件实现，`McpOAuth` 插件对应 `withOAuth` 与 `withDpop`。
- 追踪只提供 `McpInstrumentation` 接口，不含 OpenTelemetry 适配。
- 尚未实现：工作负载身份联合（SEP-1933）、事件列表的 `list_changed` 通知；TypeScript SDK 目前同样没有。

## 开发

```shell
./kotlin build -p jvm
./kotlin test --platform jvm
```

发布到本机 Maven 仓库：`./kotlin publish -m mcp4k mavenLocal`。发布新版本时推送与版本号同名的 tag，JitPack 会按 `jitpack.yml` 构建。

`conformance/` 是供[官方一致性套件](https://github.com/modelcontextprotocol/conformance)驱动的测试客户端：

```shell
./kotlin package -m conformance
npx @modelcontextprotocol/conformance@0.2.0-alpha.12 client --suite all \
  --command 'java -jar build/tasks/_conformance_executableJarJvm/conformance-jvm-executable.jar'
```

## 许可证

[Apache License 2.0](LICENSE)。本项目参考了 MCP TypeScript SDK，相关声明见 [NOTICE](NOTICE)。
