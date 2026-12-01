package com.rokidlab.phone.ai.llm

import com.rokidlab.phone.ai.verify.EffectVerification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolOutputContract] 运行时输出契约回归（P1-6）。
 *
 * 判据：只对"自发返回 JSON"的工具做最小结构校验，纯文本工具不误判；
 * 半截/缺键的 JSON 必须判 Failed（这是"成功但业务失败"最容易骗过模型的形态）。
 */
class ToolOutputContractTest {

    @Test
    fun `非法 JSON 判失败且不抛`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "{\"v\":1,\"bg\":{\"grid\":48},\"scene\":[{\"type\":\"text\"", // 半截
            requiredKeys = setOf("v", "bg", "scene"),
            claim = "编辑后的 HUD 场景 DSL",
        )
        assertTrue(v is EffectVerification.Failed)
        assertTrue((v as EffectVerification.Failed).reason.contains("不是合法 JSON"))
    }

    @Test
    fun `缺少必需键判失败`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "{\"v\":1,\"bg\":{}}",
            requiredKeys = setOf("v", "bg", "scene"),
            claim = "编辑后的 HUD 场景 DSL",
        )
        assertTrue(v is EffectVerification.Failed)
        assertTrue((v as EffectVerification.Failed).reason.contains("scene"))
    }

    @Test
    fun `结构完整判通过`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "{\"v\":1,\"bg\":{},\"scene\":[]}",
            requiredKeys = setOf("v", "bg", "scene"),
            claim = "编辑后的 HUD 场景 DSL",
        )
        assertTrue(v is EffectVerification.Verified)
    }

    @Test
    fun `纯文本返回不适用契约返回 null`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "主题「眼睛」已保存",
            requiredKeys = setOf("v", "bg", "scene"),
            claim = "编辑后的 HUD 场景 DSL",
        )
        assertNull("纯文本工具不能被 JSON 契约误判", v)
    }

    @Test
    fun `JSON 数组形态不适用对象契约`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "[1,2,3]",
            requiredKeys = setOf("v"),
            claim = "测试",
        )
        assertNull(v)
    }

    @Test
    fun `失败文案不含内部异常堆栈细节只含类名`() {
        val v = ToolOutputContract.checkJsonObject(
            result = "{broken",
            requiredKeys = setOf("v"),
            claim = "场景",
        ) as EffectVerification.Failed
        assertTrue(!v.reason.contains("\n"))
        assertTrue(v.reason.contains("JSONException") || v.reason.contains("JSON"))
    }
}
