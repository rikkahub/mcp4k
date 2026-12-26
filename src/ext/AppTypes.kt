package mcp4k.ext

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import mcp4k.types.RequestId
import mcp4k.types.Tool

@Serializable
enum class AppTheme {
    @SerialName("light") Light,
    @SerialName("dark") Dark,
}

@Serializable
enum class AppDisplayMode {
    @SerialName("inline") Inline,
    @SerialName("fullscreen") Fullscreen,

    /** 悬浮小窗。 */
    @SerialName("pip") Pip,
}

@Serializable
enum class AppPlatform {
    @SerialName("web") Web,
    @SerialName("desktop") Desktop,
    @SerialName("mobile") Mobile,
}

/** 触发该界面的工具调用。 */
@Serializable
data class AppToolInfo(val tool: Tool, val id: RequestId? = null)

@Serializable
data class AppStyles(
    /** CSS 变量，键为规范定义的名称，例如 `--color-background-primary`。 */
    val variables: Map<String, String>? = null,
    val css: Css? = null,
) {
    @Serializable
    data class Css(
        /** 加载字体的 `@font-face` 或 `@import`。 */
        val fonts: String? = null,
    )
}

/**
 * 容器尺寸，单位为 CSS 像素。
 *
 * 设置 [width]/[height] 表示该方向固定；设置 [maxWidth]/[maxHeight] 表示由界面决定，但不超过上限；都不设表示不限。
 */
@Serializable
data class AppContainerDimensions(
    val width: Double? = null,
    val maxWidth: Double? = null,
    val height: Double? = null,
    val maxHeight: Double? = null,
)

@Serializable
data class AppDeviceCapabilities(val touch: Boolean? = null, val hover: Boolean? = null)

@Serializable
data class AppSafeAreaInsets(val top: Double, val right: Double, val bottom: Double, val left: Double)

/** 告诉界面它所处的环境，全部可选。 */
@Serializable
data class AppHostContext(
    val toolInfo: AppToolInfo? = null,
    val theme: AppTheme? = null,
    val styles: AppStyles? = null,
    val displayMode: AppDisplayMode? = null,
    val availableDisplayModes: List<AppDisplayMode>? = null,
    val containerDimensions: AppContainerDimensions? = null,
    /** BCP 47，例如 `zh-CN`。 */
    val locale: String? = null,
    /** IANA 时区，例如 `Asia/Shanghai`。 */
    val timeZone: String? = null,
    val userAgent: String? = null,
    val platform: AppPlatform? = null,
    val deviceCapabilities: AppDeviceCapabilities? = null,
    val safeAreaInsets: AppSafeAreaInsets? = null,
)

/** 应用向界面提供的能力。只声明 [AppHost] 中真正实现了的。 */
data class AppHostCapabilities(
    /** [AppHost.openLink] */
    val openLinks: Boolean = false,
    /** [AppHost.callTool] */
    val serverTools: Boolean = false,
    /** [AppHost.readResource] */
    val serverResources: Boolean = false,
    /** [AppHost.onLog] */
    val logging: Boolean = false,
    /** [AppHost.sendMessage] */
    val message: Boolean = false,
    /** [AppHost.updateModelContext] */
    val updateModelContext: Boolean = false,
    /** 实际授予的权限。 */
    val permissions: Set<AppPermission> = emptySet(),
    /** 实际放行的外部来源。 */
    val csp: AppCsp? = null,
)

/** 界面在握手时提供的信息。 */
class AppInfo internal constructor(
    val name: String?,
    val version: String?,
    /** 界面支持的显示方式；null 表示没有声明。 */
    val availableDisplayModes: List<AppDisplayMode>?,
    /** 原始的 `appCapabilities`。 */
    val capabilities: JsonObject,
)
