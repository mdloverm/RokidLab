package com.rokidlab.phone.store

import android.util.Log
import com.rokidlab.phone.ai.llm.ProviderConfig
import com.rokidlab.phone.domain.AiConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分组元数据（存 `chat_groups.json`，2026-10-19 新增）。
 *
 * 一个分组 = 一套独立 agent 的配置容器：
 *   - [systemPrompt]：**分组人设**，追加到全局人设之后、会话附加提示词之前
 *     （三层顺序：全局人设 → 分组 → 会话；后两者都走轮变尾消息的追加通道，
 *     不碰 system 头部，保住 prompt 缓存前缀纪律，见 OpenAiService.buildContextTailMessage）。
 *   - [disabledTools] / [disabledMcpServers] / [disabledSkills]：**能力收窄**
 *     （2026-10-19）。三份都是**排除表**：有效能力 = 全局已开启 ∩ 本组未排除，
 *     只收窄不放宽 —— 全局关掉的任何能力，分组都开不回来（见 [com.rokidlab.phone.ai.GroupToolScope]）。
 *     典型场景：「写小说」分组排掉 shell/文件写类工具防误触，「项目维护」分组只挂该项目 MCP。
 *   - [modelProviderId] / [modelName]：**分组专属模型**（2026-12-12 多角色一期；
 *     12-13 改为「选择式」）—— 只存**引用**：供应商 id（钥匙串里的 `ProviderConfig.id`）
 *     + 模型名，baseUrl / apiKey 运行时从 `ProviderStore` 读。这样和主页面同一份钥匙串：
 *     主页面换了 key，本分组的派活立刻跟着生效，且 apiKey 不再明文落进 `chat_groups.json`。
 *   - [modelBaseUrl] / [modelApiKey] / [modelName]：**旧版手填配置**（一期原始形态，仅兼容）。
 *     12-13 前的版本把三项直接写进分组文件；新版本读到仍认（[hasModelOverride] 两条判据），
 *     但 UI 不再产出它 —— 用户一旦在 UI 里改成「选择式」，三项会被整组清空。
 *     保留是为了老用户升级后不至于突然丢配置，不是新数据的落盘格式。
 *
 * ⚠️ 分组是**辅助配置**，不是消息真相源：会话消息本体在 `chat_sessions/<id>.jsonl`，
 * 分组索引损坏最多让会话回到「未分组」（会话侧 [ChatSessionMeta.groupId] 指向不存在的
 * 分组时按未分组渲染，不丢数据），与消息文件损坏的后果不在一个量级。
 */
internal data class ChatGroupMeta(
    val id: String,
    /** 分组名（用户可改；分组在 UI 上按创建顺序排列） */
    val name: String,
    val createdAt: Long,
    /** 分组人设（追加语义，空串 = 没设） */
    val systemPrompt: String = "",
    /** 能力收窄：本分组**排除**的工具名集合（空集 = 不收窄，跟随全局开关） */
    val disabledTools: Set<String> = emptySet(),
    /** 能力收窄：本分组**排除**的 MCP server id 集合（空集 = 全部可用） */
    val disabledMcpServers: Set<String> = emptySet(),
    /** 能力收窄：本分组**排除**的技能名集合（空集 = 全部可用） */
    val disabledSkills: Set<String> = emptySet(),
    /**
     * 分组专属模型：供应商 id（指向 `ProviderStore` 里保存的一把钥匙）。
     * 非空 = 选择了某个已配置供应商；与 [modelName] 配套。
     */
    val modelProviderId: String = "",
    /** 分组专属模型：模型名（选择式下为选中的模型 id） */
    val modelName: String = "",
    /** 旧版手填配置：端点 base url（仅兼容老数据；新 UI 不再产出） */
    val modelBaseUrl: String = "",
    /** 旧版手填配置：API key（仅兼容老数据；新 UI 不再产出，也不再明文落盘） */
    val modelApiKey: String = "",
    /**
     * 是否使用**账户级（全局）长期记忆**（2026-12-17，对齐 Claude Projects 的
     * 「Use account memory」）。
     *
     * 分组自己的长期记忆在组内各对话间共享；此开关只决定本分组对话是否**额外看到**
     * 账户级记忆（未分组会话写入的 / scope=global 写入的 / 升级前的老数据）：
     *  - true（默认）：本组记忆 + 账户记忆都注入（与 Claude 默认一致）；
     *  - false：只看本组记忆，完全与账户隔离（Claude 的"保持项目记忆完全独立"）。
     * 经验教训（工具失败沉淀）不受此开关影响，恒为账户级跨组注入。
     */
    val useAccountMemory: Boolean = true,
) {

    /** 是否用「选择式」配置（providerId + 模型名齐） */
    fun usesProviderRef(): Boolean =
        modelProviderId.isNotBlank() && modelName.isNotBlank()

    /** 是否用旧版手填配置（三项全齐，仅老数据） */
    fun usesLegacyModel(): Boolean =
        modelBaseUrl.isNotBlank() && modelApiKey.isNotBlank() && modelName.isNotBlank()

    /**
     * 分组专属模型是否配好：选择式（providerId+modelName）或旧版手填（三项齐）任一成立。
     * 残缺配置（例如只选了供应商没选模型）视作没配，跟随全局 —— 避免半个配置爆 400/401。
     */
    fun hasModelOverride(): Boolean = usesProviderRef() || usesLegacyModel()

    /**
     * 旧版手填配置 → AiConfig（仅 [usesLegacyModel] 为 true 时有意义）。
     *
     * 选择式配置请走 [com.rokidlab.phone.ai.tools.RoleDispatch] 的钥匙串解析：
     * 那边要用 Context 从 ProviderStore 取 key/base，本函数拿不到 Context，故不处理选择式。
     */
    fun toAiConfig(): com.rokidlab.phone.domain.AiConfig =
        com.rokidlab.phone.domain.AiConfig(
            baseUrl = modelBaseUrl.trim(),
            apiKey = modelApiKey.trim(),
            model = modelName.trim(),
        )
}

/**
 * 分组索引的落盘格式与派生逻辑（与 [ChatSessionStore] 同一套纯 JVM 模式）。
 *
 * 存储布局（挂在会话索引旁边）：
 * ```
 * filesDir/
 *   chat_groups.json            ← 分组索引（本对象负责）
 *   chat_sessions.json          ← 会话索引（ChatSessionStore 负责，会话靠 groupId 挂到分组）
 * ```
 */
internal object ChatGroupStore {

    private const val TAG = "ChatGroupStore"

    /** 分组索引文件名 */
    const val GROUPS_FILE = "chat_groups.json"

    /** 未分组的会话归属值（分组 id 永远不为空串，见 [ChatStateHolder.newGroupId]） */
    const val UNGROUPED = ""

    /**
     * 分组索引文本 → 内存列表。
     *
     * 与会话索引同样区分「损坏」（返回 null）与「没有」（返回空列表）——
     * 但消费方（ChatStateHolder.bootstrap）对损坏的处理是**静默按空处理**：
     * 分组不是消息数据，丢配置的代价远小于丢历史，不做重建。
     */
    fun parseGroupsOrNull(text: String): List<ChatGroupMeta>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (!trimmed.startsWith("[")) {
            Log.w(TAG, "group index corrupted: not a JSON array (len=${trimmed.length})")
            return null
        }
        val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: run {
            Log.w(TAG, "group index corrupted: JSONArray parse failed")
            return null
        }
        val out = ArrayList<ChatGroupMeta>(arr.length())
        for (i in 0 until arr.length()) {
            val o = runCatching { arr.getJSONObject(i) }.getOrNull() ?: continue
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            out.add(
                ChatGroupMeta(
                    id = id,
                    name = o.optString("name").ifBlank { "分组" },
                    createdAt = o.optLong("createdAt", 0L),
                    systemPrompt = o.optString("systemPrompt"),
                    disabledTools = o.optStringArray("disabledTools"),
                    disabledMcpServers = o.optStringArray("disabledMcpServers"),
                    disabledSkills = o.optStringArray("disabledSkills"),
                    modelProviderId = o.optString("modelProviderId").trim(),
                    modelName = o.optString("modelName").trim(),
                    // 旧版手填字段：老文件里可能只有这三个，照读不误
                    modelBaseUrl = o.optString("modelBaseUrl").trim(),
                    modelApiKey = o.optString("modelApiKey").trim(),
                    // 缺省 true：老数据没有这个字段时按「使用账户记忆」处理（与升级前一致）
                    useAccountMemory = o.optBoolean("useAccountMemory", true),
                )
            )
        }
        return out
    }

    /** 内存列表 → 分组索引文本 */
    fun toGroupsJson(groups: List<ChatGroupMeta>): String = JSONArray().apply {
        groups.forEach { g ->
            put(
                JSONObject().apply {
                    put("id", g.id)
                    put("name", g.name)
                    put("createdAt", g.createdAt)
                    // 与会话索引同口径：空串不落字段，老版本读到也不出错
                    if (g.systemPrompt.isNotBlank()) put("systemPrompt", g.systemPrompt)
                    // 收窄集同理：空集不落字段（一期文件与没有收窄配置的分组
                    // 在磁盘上完全一致，二期前的版本读到也不出错）
                    if (g.disabledTools.isNotEmpty()) put("disabledTools", JSONArray(g.disabledTools.toList()))
                    if (g.disabledMcpServers.isNotEmpty()) put("disabledMcpServers", JSONArray(g.disabledMcpServers.toList()))
                    if (g.disabledSkills.isNotEmpty()) put("disabledSkills", JSONArray(g.disabledSkills.toList()))
                    // 缺省 true 不落字段（老分组文件与默认分组磁盘格式不变）
                    if (!g.useAccountMemory) put("useAccountMemory", false)
                    // 专属模型只在**配置完整**时整组落盘（与 hasModelOverride 同一条纪律）；
                    // 选择式只写引用（providerId+modelName，key 不落明文），
                    // 旧版手填数据原样保留（升级兼容，但 UI 改写后会自然消失）
                    when {
                        g.usesProviderRef() -> {
                            put("modelProviderId", g.modelProviderId)
                            put("modelName", g.modelName)
                        }
                        g.usesLegacyModel() -> {
                            put("modelBaseUrl", g.modelBaseUrl)
                            put("modelApiKey", g.modelApiKey)
                            put("modelName", g.modelName)
                        }
                    }
                }
            )
        }
    }.toString()

    /**
     * 把分组的专属模型配置解析成真正可发请求的 [AiConfig]（纯函数，JVM 可单测）。
     *
     * @param provider 按 [ChatGroupMeta.modelProviderId] 从 `ProviderStore` 取出的钥匙串配置；
     *   选择式下调用方须传它（取不到就传 null → 跟随全局，不猜）。旧版手填配置忽略此参数。
     * @return null = 没配或配置残缺/钥匙失效，跟随全局模型
     *
     * 为什么钥匙串解析放在调用方而不是本 store：读 `ProviderStore` 要 Context，
     * 而本对象是纯 JVM 落盘层（单测造不出 Context）—— 把「读盘」留给 Android 侧，
     * 这里只做「拿到钥匙后如何组装」的纯逻辑，两端职责干净。
     */
    fun resolveModelConfig(
        group: ChatGroupMeta,
        provider: ProviderConfig?,
    ): AiConfig? = when {
        group.usesProviderRef() -> {
            val p = provider
            if (p != null && p.apiKey.isNotBlank() && p.baseUrl.isNotBlank()) {
                AiConfig(baseUrl = p.baseUrl.trim(), apiKey = p.apiKey.trim(), model = group.modelName.trim())
            } else {
                null // 供应商钥匙被删/失效：跟随全局，不用残缺配置硬发请求
            }
        }
        group.usesLegacyModel() -> group.toAiConfig()
        else -> null
    }

    /**
     * **有效对话模型** = 分组专属模型 ?: 全局有效配置（纯函数，JVM 可单测）。
     *
     * 为什么是「分组压全局」而不是两者并存：模型是**二选一**的事实 —— 一轮请求只能打
     * 一个端点、一个模型名。分组是用户为这组会话显式做的更具体选择，全局是默认档，
     * 具体压默认（与提示词的「全局 → 分组 → 会话」同一优先级方向）。
     *
     * 只接管「用哪个模型」三要素，[global] 的其余字段原样保留：
     * [AiConfig.quizInstruction] 是**拍照答题**的全局偏好，与选哪家模型无关。
     *
     * @param groupOverride 分组解析结果（`resolveModelConfig`）；null = 没配/残缺 → 跟随全局
     */
    fun resolveEffective(global: AiConfig, groupOverride: AiConfig?): AiConfig =
        groupOverride?.let { it.copy(quizInstruction = global.quizInstruction) } ?: global

    /**
     * 分组排列：按创建先后（先建的在前）。分组不是按「最近使用」排的东西 ——
     * 它是用户心智里的固定架子（写代码的 / 维护某项目的），顺序稳定才好找。
     */
    fun sorted(groups: List<ChatGroupMeta>): List<ChatGroupMeta> =
        groups.sortedWith(compareBy<ChatGroupMeta> { it.createdAt }.thenBy { it.id })

    /**
     * 读一个字符串数组字段；缺字段 / 类型不对 / 含空串一律按空集。
     *
     * 空串元素要滤掉：它会在装配侧把「空名」当成一个被排除的工具
     * （虽然实际上没有工具叫空名，但污染集合的等值判断 —— 缓存键与
     * `GroupToolScope` 的 data class equals 都拿集合比相等）。
     */
    private fun JSONObject.optStringArray(key: String): Set<String> {
        val arr = optJSONArray(key) ?: return emptySet()
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i).trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }
}
