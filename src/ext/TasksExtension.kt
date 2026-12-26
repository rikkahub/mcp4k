package mcp4k.ext

import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mcp4k.client.Client
import mcp4k.client.ClientExtension
import mcp4k.client.ClientExtensionContext
import mcp4k.protocol.RequestOptions
import mcp4k.types.CallToolResult
import mcp4k.types.McpSdkException
import mcp4k.types.SdkErrorCode
import mcp4k.types.Tool
import mcp4k.util.AtomicMap
import mcp4k.util.EmptyJsonObject
import mcp4k.util.McpJson
import mcp4k.util.stringOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class TaskStatus {
    @SerialName("working") Working,

    /** 需要通过 [TasksExtension.update] 提交输入。 */
    @SerialName("input_required") InputRequired,
    @SerialName("completed") Completed,
    @SerialName("failed") Failed,
    @SerialName("cancelled") Cancelled,
    ;

    val isTerminal: Boolean get() = this == Completed || this == Failed || this == Cancelled
}

@Serializable
data class TaskError(val code: Int, val message: String, val data: JsonElement? = null)

@Serializable
data class Task(
    val taskId: String,
    val status: TaskStatus,
    val createdAt: String,
    val lastUpdatedAt: String,
    val statusMessage: String? = null,
    /** 服务器保留任务的时长，null 表示不限。 */
    val ttlMs: Long? = null,
    /** 服务器建议的轮询间隔。 */
    val pollIntervalMs: Long? = null,
    /** 仅 [TaskStatus.InputRequired]：key → 内嵌请求。 */
    val inputRequests: JsonObject? = null,
    /** 仅 [TaskStatus.Completed]：原始结果。 */
    val result: JsonObject? = null,
    /** 仅 [TaskStatus.Failed]。 */
    val error: TaskError? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
) {
    /** 把 [result] 解析为工具结果；任务尚未完成时为 null。 */
    fun toolResult(): CallToolResult? = result?.let { McpJson.decodeFromJsonElement(CallToolResult.serializer(), it) }
}

/** 服务器可以立即给出结果，也可以转为后台任务。 */
sealed interface CallToolOutcome {
    data class Result(val result: CallToolResult) : CallToolOutcome
    data class Started(val task: Task) : CallToolOutcome
}

/**
 * 长任务扩展：工具调用可以在服务器后台运行，由客户端轮询结果。
 *
 * 装入 `ClientOptions.extensions` 后，用它的 [callTool] 代替 `Client.callTool`。
 */
class TasksExtension : ClientExtension {
    override val id: String get() = ID

    @Volatile
    private var attached: Client? = null
    private val client: Client
        get() = attached ?: throw McpSdkException(SdkErrorCode.NotConnected, "TasksExtension is not installed on a client")
    private val outputChecks = AtomicMap<String, (JsonObject) -> Unit>()

    override fun setup(context: ClientExtensionContext) {
        check(attached == null) { "TasksExtension is already installed on a client" }
        attached = context.client
        context.capability(EmptyJsonObject)
        context.acceptResultType("tools/call", "task")
    }

    suspend fun callTool(
        name: String,
        arguments: JsonObject? = null,
        options: RequestOptions = RequestOptions.Default,
        toolDefinition: Tool? = null,
    ): CallToolOutcome {
        val call = client.callToolRaw(name, arguments, options, toolDefinition, acceptExtensionTypes = true)
        if (call.raw["resultType"].stringOrNull == "task") {
            val task = client.decode("tools/call", call.raw, Task.serializer())
            outputChecks[task.taskId] = call.validateOutput
            return CallToolOutcome.Started(task)
        }
        val result = client.decode("tools/call", call.raw, CallToolResult.serializer())
        call.validateOutput(call.raw)
        return CallToolOutcome.Result(result)
    }

    suspend fun get(taskId: String, options: RequestOptions = RequestOptions.Default): Task {
        val task = client.request("tasks/get", taskParams(taskId), Task.serializer(), options)
        val missing = when (task.status) {
            TaskStatus.InputRequired -> task.inputRequests == null
            TaskStatus.Completed -> task.result == null
            TaskStatus.Failed -> task.error == null
            else -> false
        }
        if (missing) throw McpSdkException(SdkErrorCode.InvalidResult, "Task '$taskId' is ${task.status} but lacks the matching payload")
        if (task.status.isTerminal) {
            val check = outputChecks.remove(taskId)
            if (check != null && task.result != null) {
                client.decode("tasks/get", task.result, CallToolResult.serializer())
                check(task.result)
            }
        }
        return task
    }

    /** 提交输入；[inputResponses] 的 key 与 [Task.inputRequests] 对应。 */
    suspend fun update(taskId: String, inputResponses: Map<String, JsonElement>, options: RequestOptions = RequestOptions.Default) {
        client.requestRaw(
            "tasks/update",
            buildJsonObject {
                put("taskId", taskId)
                put("inputResponses", JsonObject(inputResponses))
            },
            options,
        )
    }

    /** 请求取消任务；是否真正取消以之后的状态为准。 */
    suspend fun cancel(taskId: String, options: RequestOptions = RequestOptions.Default) {
        client.requestRaw("tasks/cancel", taskParams(taskId), options)
    }

    /** 轮询直到任务结束。[onUpdate] 每次查询后调用，可在其中处理 [TaskStatus.InputRequired]。 */
    suspend fun waitFor(taskId: String, pollInterval: Duration? = null, onUpdate: suspend (Task) -> Unit = {}): Task {
        while (true) {
            val task = get(taskId)
            onUpdate(task)
            if (task.status.isTerminal) return task
            delay(pollInterval ?: task.pollIntervalMs?.milliseconds ?: 1.seconds)
        }
    }

    private fun taskParams(taskId: String) = buildJsonObject { put("taskId", taskId) }

    companion object {
        const val ID: String = "io.modelcontextprotocol/tasks"
    }
}
