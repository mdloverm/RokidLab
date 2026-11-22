package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * save_code_file 落盘前的「宿主未配置 API」拦截（AiuiProject.validateHostCapabilities）。
 *
 * 背景：aiui-dev 技能文档同步官方 main，可能超前于本端 ink runtime / 宿主能力；
 * 生成时静态拦截 + 纠偏提示，让 agent 在工具循环里自动重写，不等真机报错。
 * 用例全部取自 lab-runtime §9.01 记录过的真实踩坑形态。
 */
class AiuiHostApiGateTest {

    @Test
    fun `geolocation 直调必须被拦`() {
        val code = "onTap() { navigator.geolocation.getCurrentPosition(p => this.setData({pos: p})); }"
        val err = AiuiProject.validateHostCapabilities(code)
        assertTrue(err != null && err.contains("navigator.geolocation"))
        assertTrue(err!!.contains("get_location")) // 纠偏提示必须指到工具口
    }

    @Test
    fun `maps 系统导航必须被拦`() {
        val code = "const caps = await navigator.maps.getCapabilities();"
        val err = AiuiProject.validateHostCapabilities(code)
        assertTrue(err != null && err.contains("navigator.maps"))
    }

    @Test
    fun `点号夹空白的变体也必须被拦`() {
        val code = "navigator . geolocation . watchPosition(cb);"
        assertTrue(AiuiProject.validateHostCapabilities(code) != null)
    }

    @Test
    fun `两种命中必须在同一条报错里全部列出`() {
        val code = "navigator.geolocation.getCurrentPosition(f); navigator.maps.navigate({});"
        val err = AiuiProject.validateHostCapabilities(code)!!
        assertTrue(err.contains("navigator.geolocation"))
        assertTrue(err.contains("navigator.maps"))
    }

    @Test
    fun `正确的工具口写法必须放行`() {
        val code = """
            onLoad() {
              globalThis.Lab.callTool('get_location', {}, (res) => {
                this.setData({ loc: res });
              });
            }
        """.trimIndent()
        assertNull(AiuiProject.validateHostCapabilities(code))
    }

    @Test
    fun `已配置的 navigator 能力不得误杀`() {
        // navigator.connection / onLine 由 ink runtime 提供（InkView.Network），不在拦截名单
        val code = "console.log(navigator.onLine, navigator.connection.type);"
        assertNull(AiuiProject.validateHostCapabilities(code))
    }

    @Test
    fun `普通业务代码零命中`() {
        val code = """
            <script setup>
            export default {
              data: { list: [] },
              onLoad() { this.setData({ list: [1, 2, 3] }); },
            }
            </script>
        """.trimIndent()
        assertNull(AiuiProject.validateHostCapabilities(code))
    }

    @Test
    fun `报错文案必须指向 lab-runtime 权威`() {
        val err = AiuiProject.validateHostCapabilities("navigator.geolocation.getCurrentPosition(f)")!!
        assertTrue(err.contains("lab-runtime"))
    }

    @Test
    fun `拦截名单上限检查（防手滑把已配置能力加进来）`() {
        // 名单是「调用必失败」的白纸黑字；真误杀一次生成就会被阻断，这里钉住规模
        assertEquals(2, AiuiProject.unconfiguredHostApiCount())
    }
}
