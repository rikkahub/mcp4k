# 扩展

扩展是 MCP 核心协议之外的可选能力，客户端和服务器都支持时才会启用。

| 扩展 | 标识 | 入口 | 用途 |
| --- | --- | --- | --- |
| [Tasks](#tasks) | `io.modelcontextprotocol/tasks` | `TasksExtension` | 让耗时的工具在服务器后台运行 |
| [Skills](#skills) | `io.modelcontextprotocol/skills` | `SkillsClient` | 读取服务器提供的技能 |
| [Events](#events) | `io.modelcontextprotocol/events` | `EventsExtension` | 订阅服务器的事件 |
| [MCP Apps](#mcp-apps) | `io.modelcontextprotocol/ui` | `AppsExtension`、`AppBridge` | 显示工具附带的 HTML 界面 |

`*Extension` 需要在创建客户端时装入，每个实例只能用于一个 `Client`；`SkillsClient` 直接包装已有的 `Client`：

```kotlin
val tasks = TasksExtension()
val events = EventsExtension()
val apps = AppsExtension()
val client = Client(Implementation("my-app", "1.0.0"), ClientOptions(extensions = listOf(tasks, events, apps)))

val skills = SkillsClient(client)
```

## Tasks

用 `tasks.callTool` 代替 `client.callTool`。工具可能立即返回，也可能转为后台任务：

```kotlin
when (val outcome = tasks.callTool("build")) {
    is CallToolOutcome.Result -> println(outcome.result)
    is CallToolOutcome.Started -> println(tasks.waitFor(outcome.task.taskId).toolResult())
}
```

- `waitFor` 按服务器建议的间隔轮询，直到任务结束；也可以用 `get` 自行查询。
- 任务失败或被取消时 `toolResult()` 为 null，原因见 `status` 与 `error`。
- 任务状态为 `InputRequired` 时用 `update` 提交输入，`cancel` 请求取消。

## Skills

```kotlin
for (skill in skills.list().skills) {
    println(skill.name + ": " + skill.description)
    println(skills.read(skill).body)               // SKILL.md 正文
}
```

- `read(skill, "scripts/run.py")` 读取技能中的其他文件，不能读到技能目录之外。
- 文件的大小、摘要与 frontmatter 都会核对，不一致时抛出 `SkillVerificationException`。内容由服务器动态生成的技能（`files` 为 null）没有摘要可核对，`verified` 为 false。
- 遇到不合规的条目时 `list` 默认抛出异常；`SkillsClient(client, skipInvalid = true)` 会跳过它们，并在 `invalid` 中列出。

## Events

仅支持 `2026-07-28` 协议的连接，可用 `events.isSupported` 判断。

```kotlin
val subscription = events.subscribe(EventSubscribeOptions("order.created"))
subscription.events.collect { println(it.data) }
```

- 断线会自动恢复；`subscription.cursor` 可持久化，下次订阅时传入即可从该处继续。
- 停止收集不会取消订阅，用完必须调用 `subscription.close()`。
- 按 webhook、推送、轮询的顺序选择双方都支持的方式，也可以用 `delivery` 指定。
- 使用 webhook 时需要在创建 `EventsExtension` 时传入 `WebhookOptions`，并把收到的请求交给 `events.handleWebhook`。

## MCP Apps

服务器可以为工具提供 HTML 界面，例如图表、表单或文件上传。SDK 负责读取界面以及应用与界面之间的通信，显示 HTML（如用 WebView）由应用实现。

### 找到并读取界面

```kotlin
val tool = client.listTools().tools.first { it.uiResourceUri != null }
val resource = apps.read(tool.uiResourceUri!!)
```

`isVisibleToModel` 为 false 的工具只供界面调用，不要交给模型。

### 连接界面

```kotlin
val host = object : AppHost {
    override suspend fun callTool(name: String, arguments: JsonObject?) = apps.callTool(name, arguments)
}
val transport = AppMessageTransport { text -> postToWebView(text) }
val bridge = AppBridge(host, Implementation("my-app", "1.0.0"), AppHostCapabilities(serverTools = true))

bridge.connect(transport)
// 加载 resource.html；收到界面的消息时调用 transport.receive(text)

bridge.sendToolInput(arguments)
bridge.sendToolResult(client.callTool(tool.name, arguments))

bridge.teardown() // 移除界面之前调用
```

- 每个界面使用一个 `AppBridge`，先 `connect` 再加载 HTML，以免错过第一条消息。
- `sendToolInput` 与 `sendToolResult` 会等待界面就绪，不需要自行判断时机。
- 主题、尺寸、语言等通过 `AppHostContext` 告诉界面，变化时调用 `updateHostContext`。

### 处理界面的请求

覆盖 `AppHost` 中需要的函数，并在 `AppHostCapabilities` 中声明对应能力。没有覆盖的请求会回复 Method not found。

| 函数 | 能力 | 用途 |
| --- | --- | --- |
| `callTool` | `serverTools` | 调用同一服务器上的工具 |
| `readResource` | `serverResources` | 读取同一服务器上的资源 |
| `openLink` | `openLinks` | 在浏览器中打开链接 |
| `sendMessage` | `message` | 以用户身份发送消息 |
| `updateModelContext` | `updateModelContext` | 更新提供给模型的上下文 |
| `requestDisplayMode` | `AppHostContext.availableDisplayModes` | 切换内嵌、全屏、小窗 |
| `onSizeChanged` | 无需声明 | 内容尺寸变化 |
| `onLog` | `logging` | 界面的日志 |
| `onTeardownRequested` | 无需声明 | 界面希望关闭自己 |

### 安全

界面来自服务器，内容不可信：

- 与应用自身的页面隔离，不要让它访问应用的接口、文件或 Cookie。
- 加载时让 `resource.contentSecurityPolicy` 生效，它只放行服务器声明过的来源。
- 用 `apps.callTool` 转发工具调用，它会拒绝没有对界面开放的工具。
- `openLink` 收到的地址未经检查，打开前应确认协议；`permissions` 是界面的申请，是否授予由应用决定。

### 范围

按 2026-01-26 稳定版规范实现。草案中的入口、状态保存、采样、文件下载等未包含，需要时可用 `bridge.setRequestHandler` 自行处理。
