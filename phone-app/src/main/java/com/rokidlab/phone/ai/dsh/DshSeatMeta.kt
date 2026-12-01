package com.rokidlab.phone.ai.dsh

import org.json.JSONObject

/**
 * 槽位**声明元信息**（2026-11-24 第十二批：会话体内槽需要「带参注册」）。
 *
 * ## 为什么需要它
 * 官方槽位的 `def` 不只是 `{name}`——有些槽的声明本身携带参数：
 * - `conversation.chat.markdown.fence`（hoc 型）：声明「我接管哪种语言的代码块」；
 * - 其它 hoc/keyed 槽将来也可能带参数。
 *
 * Lab 的槽位上报原来只报**槽名**（`slots: ["a","b"]`），信息不够：
 * 插件注册了 fence 槽但 Lab 不知道该接管哪种语言 ⇒ 只能盲抢第一个代码块（把普通 bash 也抢走）。
 * 因此上报里增补 `slotMeta`（**向后兼容**：不改 `slots` 数组的形状，老测试与老 host 都能跑）。
 *
 * ## 判据：未声明语言 = 不接管（fail-closed）
 * 官方 hoc 型的 `MarkdownDelegateFenceInfo` 自己决定接管范围；Lab 无法执行插件的判断逻辑
 * （那是 JS 函数），只能读**静态声明**。没声明语言就什么都不接管——"抢走全部代码块"
 * 比"不接管"坏得多（用户会看到所有代码块被塞进一个 WebView）。
 */
data class DshSeatMeta(
    /**
     * fence 接管语言（小写、去空白；支持 `text` / `python` 这类 info string 的语言标签）。
     * 空 = 不接管（fail-closed）。
     */
    val languages: Set<String> = emptySet(),
) {
    companion object {
        /**
         * 从 def 的声明 JSON 解析。
         *
         * 兼容三种写法（插件作者习惯不一）：
         * - `{language: "mermaid"}`
         * - `{languages: ["mermaid","dot"]}`
         * - `{lang: "mermaid"}`（少数包用短名）
         *
         * 一律小写 + trim；非字符串/空串跳过。
         */
        fun parse(json: JSONObject?): DshSeatMeta {
            if (json == null) return DshSeatMeta()
            val out = LinkedHashSet<String>()
            json.optJSONArray("languages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val v = arr.opt(i)
                    if (v is String && v.isNotBlank()) out += v.trim().lowercase()
                }
            }
            for (key in listOf("language", "lang")) {
                val v = json.opt(key)
                if (v is String && v.isNotBlank()) out += v.trim().lowercase()
            }
            return DshSeatMeta(out)
        }
    }
}
