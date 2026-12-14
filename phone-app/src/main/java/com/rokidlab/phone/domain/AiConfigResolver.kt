package com.rokidlab.phone.domain

import android.content.Context
import com.rokidlab.phone.glasses.AiChannel
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.AI_PREFS
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_API_KEY
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_BASE_URL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_LOCAL_MODEL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_MODE
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_MODEL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_USE_LOCAL
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_QUIZ_INSTRUCTION
import com.rokidlab.phone.util.SecretStore

/**
 * `AI_PREFS` 两个槽位的**唯一读取实现**（纯静态，只需 Context）。
 *
 * ## 为什么要有这一层（2026-12-13）
 * 改造前同一份读盘逻辑散在三处：
 *   - [AiConfigService.getAiConfig] / [getOnlineAiConfig]（有 session 实例）；
 *   - `DshPetHostBridge.onlineConfig`（只有 Context，于是**自己抄了一遍**，还顺手把
 *     "本地模型档"整段丢掉 —— 桌宠因此永远用不了 Ollama，报错却说"没配在线模型"）；
 *   - `DshCtxServiceBridge` 经上一条间接复用。
 * 三处口径并存，漂移只是时间问题（已经漂了一次）。现在全部委托到这里：
 * **想改"当前用哪个模型"的判定，只有这一个文件**。
 *
 * ## 两个槽位的语义差别（别合并）
 * - [online]：在线槽位**原始值**，不看本地开关。设置页表单回填、下发眼镜端、
 *   余额查询用它 —— 即使当前在本地档，也要能读到"用户最后保存的在线服务"。
 * - [global]：**本地档 ?: 在线槽位**，即"这台设备当前默认会打哪儿"。
 *
 * ## 三层优先级（2026-12-13 定稿）
 * ```
 * 会话所属分组的专属模型  >  global（本地档 ?: 在线槽位）
 * ```
 * 「分组压全局」只在 [effectiveForCurrentSession] 里叠加一次 —— 那是**唯一**含分组的
 * 出口。直接用 [global] 的调用方等于宣告"我不要会话上下文"（例如下发眼镜端：
 * 眼镜唤醒词直答没有会话概念）。
 *
 * ⚠️ 曾经踩过的坑（2026-12-13 用户实测）：分组模型只接进了「角色派活」一条链，
 * 主对话仍读全局 ⇒ 分组选好的模型"派活时生效、自己聊天时不生效"。修法不是给每条链
 * 各加一次判断，而是把「用哪个模型」收成一个出口，谁也不再自己拼。
 */
internal object AiConfigResolver {

    /**
     * 在线槽位原始配置（不看本地开关）。
     *
     * 逐字搬迁自 `AiConfigService.getOnlineAiConfig`（行为零变更）：空值回落到
     * 默认端点/模型，保证返回的永远是一份**可发请求**的形状，而不是半空对象。
     */
    fun online(ctx: Context): AiConfig {
        val prefs = ctx.applicationContext.getSharedPreferences(AI_PREFS, 0)
        val baseUrl = prefs.getString(KEY_AI_BASE_URL, "").orEmpty().ifBlank { "https://api.deepseek.com" }
        val apiKey = SecretStore.get(prefs, KEY_AI_API_KEY).orEmpty()
        val model = prefs.getString(KEY_AI_MODEL, "").orEmpty().ifBlank { "deepseek-chat" }
        val mode = prefs.getString(KEY_AI_MODE, AiChannel.AI_MODE_CUSTOM).orEmpty().ifBlank { AiChannel.AI_MODE_CUSTOM }
        val quizInstruction = prefs.getString(KEY_QUIZ_INSTRUCTION, "").orEmpty()
        return AiConfig(baseUrl, apiKey, model, mode, quizInstruction)
    }

    /**
     * 全局有效配置：本地模型开启**且已选模型** → 指向本机 Ollama；否则在线槽位。
     *
     * 逐字搬迁自 `AiConfigService.getAiConfig`。`useLocal=true` 但模型名为空时故意回落到
     * 在线槽位（而不是返回一个 baseUrl 指向 Ollama、model 为空的坏配置）。
     */
    fun global(ctx: Context): AiConfig {
        val prefs = ctx.applicationContext.getSharedPreferences(AI_PREFS, 0)
        val quizInstruction = prefs.getString(KEY_QUIZ_INSTRUCTION, "").orEmpty()
        if (prefs.getBoolean(KEY_AI_USE_LOCAL, false)) {
            val localModel = prefs.getString(KEY_AI_LOCAL_MODEL, "").orEmpty()
            if (localModel.isNotBlank()) {
                return AiConfig(
                    baseUrl = com.rokidlab.phone.ai.LocalOllamaManager.CHAT_BASE,
                    apiKey = "",
                    model = localModel,
                    mode = AiChannel.AI_MODE_CUSTOM,
                    quizInstruction = quizInstruction,
                )
            }
        }
        return online(ctx)
    }

    /**
     * **当前会话真正会用的对话配置** = 分组专属模型 ?: [global]。
     *
     * 这是全项目**唯一含分组**的配置出口。所有"用户看得见的行为"都在这里取：
     * 主对话装配、输入栏模型标识、桌宠（对话/碎碎念/余额）、dsh 插件的 ctx 三座位。
     *
     * ## 为什么不叫 chatConfig、为什么不是 [global] 加个参数
     * 曾经有一版把「分组」当成"只有主对话才需要"的东西，于是桌宠用了 [global] ——
     * 用户在「写作」分组换成智谱，回到桌面桌宠还在用 DeepSeek，观感上就是"设置没生效"。
     * 桌宠确实是全局悬浮窗、没有自己的会话，但**它替谁说话**这件事，用户心智里就是
     * "我正在用的那个模型" —— 也就是 `currentSessionId` 指向的会话所属分组。
     * 把它降级成"没有会话概念"是我把实现细节当成了产品语义。
     *
     * ## 降级路径（全部回落全局，绝不抛）
     * - 还没 bootstrap / 没有任何会话 → [ChatStateHolder.currentGroupId] 返回空串 → null；
     * - 会话未分组 → null；
     * - 分组没配模型、配置残缺、供应商钥匙被删 → `resolveModelConfig` 返回 null。
     * 三种情况都得到 [global]，即"跟随全局"。
     *
     * ⚠️ 线程：可从任意线程调用（桌宠跑在 JavaBridge 线程）。只读 Compose 快照状态，
     * 与 `currentGroupToolScope` 同一套"读快照、返回不可变值"的纪律。
     */
    fun effectiveForCurrentSession(ctx: Context): AiConfig =
        com.rokidlab.phone.store.ChatGroupStore.resolveEffective(
            global = global(ctx),
            groupOverride = com.rokidlab.phone.store.ChatStateHolder
                .currentGroupModelConfig(ctx.applicationContext),
        )

    /**
     * 这份配置能不能直接发对话请求（纯函数，JVM 可测）。
     *
     * 两种合法形态：本地端点（不需要 key）、在线端点（必须 key）。其余一律不可用 ——
     * 拿空 key 硬发只会换来 401，再把"密钥无效"当结论暴露给用户。
     */
    fun isChatUsable(baseUrl: String, apiKey: String): Boolean =
        com.rokidlab.phone.ai.llm.LlmRegistry.isLocalBase(baseUrl) || apiKey.isNotBlank()
}
