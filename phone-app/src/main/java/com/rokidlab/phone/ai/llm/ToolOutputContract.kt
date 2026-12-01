package com.rokidlab.phone.ai.llm

import com.rokidlab.phone.ai.verify.EffectVerification
import org.json.JSONObject

/**
 * 工具**运行时输出契约**校验（P1-6）。
 *
 * ## 为什么不叫 "output schema 校验"
 * DSH 的 output.schema 依赖每个工具声明 JSON Schema；Lab 的 125 个工具统一返回无信封的
 * `String`（纯文本 / JSON 文本 / 错误文本混用），`ToolEntry.schema` 只有输入契约。
 * 给全量工具硬造 output schema 只会得到一个"永远通过"的摆设（纯文本工具一律无法校验），
 * 那是**假严谨**。所以本类只对**自发返回结构化 JSON 的少数工具**做最小契约校验：
 * 结果必须是合法 JSON 对象、且带该工具承诺的必需键——这正是"成功但业务失败"里
 * 最容易被模型误读成成功的一类（返回被截断 / 半截 JSON / 结构漂移）。
 *
 * ## 归属
 * 校验结果复用 [EffectVerification] 三态，走 `ToolRegistry.execute → EffectVerifiers.decorate`
 * 的**唯一工具结果通道**，不新造第二套错误类型。校验失败不抛异常、不自动重试，
 * 而是追加"核验失败"文本交给模型如实回报（与既有核验器同一纪律）。
 *
 * 纯 JVM 对象（Exception / JSONObject 均为纯 Java），可被 JVM 单测直接覆盖。
 */
object ToolOutputContract {

    /**
     * 对一段工具返回文本做最小结构校验。
     *
     * @param result 工具的原始返回文本
     * @param requiredKeys `result` 必须是 JSON 对象，且含这些键（键存在即可，不校验值的类型——
     *   类型交给消费方，避免把契约做成第二个 schema 引擎）
     * @param claim 用于纠正文案的"声称内容"描述，如「编辑后的 HUD 场景 DSL」
     * @return null = 不适用（文本不是 JSON 形态，交给别的核验器/不核验）；
     *   Verified / Failed = 校验结论。
     */
    fun checkJsonObject(
        result: String,
        requiredKeys: Set<String>,
        claim: String,
    ): EffectVerification? {
        val trimmed = result.trim()
        // 只核验**看起来是 JSON 对象开头**的返回：纯文本工具不归本契约管。
        // ⚠️ 不能用 endsWith("}") 排除半截 JSON —— 生成被截断（没有收尾 }）恰恰是最该
        // 判 Failed 的形态，放过它等于把这类故障永久隐身。
        if (!trimmed.startsWith("{")) return null
        val obj = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            return EffectVerification.Failed(
                "工具返回的$claim 不是合法 JSON（${e.javaClass.simpleName}），可能是生成被截断；不要把这段内容当成有效结果使用",
            )
        }
        val missing = requiredKeys.filter { !obj.has(it) }
        if (missing.isNotEmpty()) {
            return EffectVerification.Failed(
                "工具返回的$claim 缺少必需字段 ${missing.joinToString("、")}——结构不完整，不要向用户宣称已生效",
            )
        }
        return EffectVerification.Verified("$claim 结构完整")
    }
}
