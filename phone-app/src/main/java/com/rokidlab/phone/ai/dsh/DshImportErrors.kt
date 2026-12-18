package com.rokidlab.phone.ai.dsh

/**
 * DSH 生态导入/下载失败的机读错误码。
 *
 * 2026-12-14（P2-A）：此前 UI 侧用 `reason.contains("entry")` / `contains("404")` 猜语义，
 * 同一英文片段会跨 MCP / 技能 / 侧栏误命中（例如 "no resolvable entry in package.json"
 * 同时像 "no package.json" 和 "entry"，"404" 会命中任意含 404 的文件名/字节数）。
 * 这里把「英文技术串 → 稳定的机读 code」收敛到一处，UI 与日志只消费 [code]，
 * [detail] 保留原文用于兜底展示与排查。
 */
enum class DshImportErrorCode {
    /** 包内没有可用图片（桌宠皮肤）。 */
    NO_IMAGE,
    /** 包内没有可用壁纸。 */
    NO_WALLPAPER,
    /** 没有可识别的主题 CSS 变量。 */
    NO_THEME_VARS,
    /** 没有 client.js（侧栏插件）。 */
    NO_CLIENT,
    /** client.js 未注册侧栏槽位。 */
    NO_SLOT,
    /** 没有 package.json（MCP / 侧栏）。 */
    NO_MANIFEST,
    /** 没有 SKILL.md（技能包）。 */
    NO_SKILL,
    /** package.json 里没有可解析的入口，或入口文件未随包落盘。 */
    NO_ENTRY,
    /** 宿主半插件包缺宿主入口：无 dsh.bundle.patch / 挂载文件不在包内 / 挂载行为空。 */
    NO_HOST_ENTRY,
    /** 单条/总量超限（包体）。 */
    TOO_LARGE,
    /** 技能包文本总量超限（与包体上限是两套文案/上限）。 */
    SKILL_TOO_LARGE,
    /** 网络 404。 */
    NOT_FOUND,
    /** 超时 / 超出下载预算。 */
    TIMEOUT,
    /** 域名解析失败 / 连接被拒 / 网络不可达。 */
    UNREACHABLE,
    /** 未知，保留原文由调用方兜底。 */
    UNKNOWN,
}

data class DshImportFailure(
    val code: DshImportErrorCode,
    val detail: String,
)

private val HTTP_404 = Regex("""(?:^|[\s:(\[])(?:HTTP\s+)?404(?!\d)""", RegexOption.IGNORE_CASE)

/**
 * 把 importer / 下载层返回的英文技术串分类为机读错误码。
 *
 * 匹配规则是**有序且互斥**的：先匹配更长、更具体的模式，避免 `contains("entry")`
 * 这类宽泛子串把另一种错误吞掉。未知串落 [DshImportErrorCode.UNKNOWN]，
 * 调用方应显示原文而不是猜一个语义。
 */
object DshImportErrors {
    fun classify(raw: String?): DshImportFailure {
        val r = raw?.trim().orEmpty()
        val code = when {
            r.equals("no usable image in package", true) -> DshImportErrorCode.NO_IMAGE
            r.equals("no usable wallpaper image", true) -> DshImportErrorCode.NO_WALLPAPER
            r.equals("no recognizable theme variables", true) -> DshImportErrorCode.NO_THEME_VARS
            r.equals("no client.js in package", true) -> DshImportErrorCode.NO_CLIENT
            r.equals("client.js registers no sidebar slot", true) -> DshImportErrorCode.NO_SLOT
            r.equals("no package.json in package", true) ||
                r.equals("no package.json", true) -> DshImportErrorCode.NO_MANIFEST
            r.equals("no SKILL.md in package", true) ||
                r.equals("no SKILL.md", true) -> DshImportErrorCode.NO_SKILL
            // 先于 NO_MANIFEST 的宽泛匹配：入口缺失与清单缺失是两种错误。
            r.equals("no resolvable entry in package.json", true) ||
                r.startsWith("entry missing in package", true) -> DshImportErrorCode.NO_ENTRY
            // 宿主半插件（2026-12-17 第 2 步 B）：缺挂载声明 / 挂载文件不在包内 / 挂载行为空
            // （空 patch 需要 profile 手动配置才生效，在 Lab 里装上也没有可运行行）。
            r.equals("no host entry in package", true) ||
                r.equals("host patch file missing in package", true) ||
                r.equals("host patch has no mount rows", true) -> DshImportErrorCode.NO_HOST_ENTRY
            r.equals("skill pack oversize", true) -> DshImportErrorCode.SKILL_TOO_LARGE
            r.startsWith("image too large", true) ||
                r.startsWith("tar entry too large", true) ||
                r.startsWith("tar too large", true) ||
                r.startsWith("response too large", true) -> DshImportErrorCode.TOO_LARGE
            r.contains("budget exceeded", true) ||
                r.contains("timed out", true) ||
                r.contains("timeout", true) -> DshImportErrorCode.TIMEOUT
            r.contains("Unable to resolve host", true) ||
                r.contains("Connection refused", true) ||
                r.contains("Network is unreachable", true) ||
                r.contains("Failed to connect", true) -> DshImportErrorCode.UNREACHABLE
            // 只认独立的 404 状态码/短语，不认文件名或字节数里的 404。
            HTTP_404.containsMatchIn(r) -> DshImportErrorCode.NOT_FOUND
            else -> DshImportErrorCode.UNKNOWN
        }
        return DshImportFailure(code, r)
    }
}
