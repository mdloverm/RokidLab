package com.rokidlab.phone.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * save_code_file 落盘前的 ink 结构拦截：微信小程序 `methods:{}` 包裹（2026-12-07 today-news 真机事故）。
 *
 * 事故：AI 把页面方法写进 `methods: { tick(){...}, loadLocation(){...} }`，ink 运行时不挂到实例，
 * onLoad 首句 `this.tick()` 即抛 TypeError: not a function，整页停在初始占位值。
 * 静态拦截 + 纠偏提示让 agent 在工具循环里当场重写，不等真机黑屏/空数据。
 */
class AiuiInkStructureGateTest {

    private val sfc = """
        <script def>
        {"navigationBarTitleText":"测试"}
        </script>
        <script setup>
        export default {
          data: { v: 1 },
          onLoad() { this.tick(); }
          %s
        }
        </script>
        <page><text>{{ v }}</text></page>
        <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
    """

    @Test
    fun `methods 包裹必须被拦且提示平铺写法`() {
        val page = sfc.format("""
          , methods: { tick() { this.setData({ v: 2 }); } }
        """.trimIndent())
        val err = AiuiProject.validateInkContent(page)
        assertTrue(err != null)
        assertTrue(err!!.contains("methods"))
        assertTrue(err.contains("export default"))
        assertTrue(err.contains("平铺"))
    }

    @Test
    fun `顶层平铺方法不得误杀`() {
        val page = sfc.format("""
          , tick() { this.setData({ v: 2 }); },
          onKeyDown(e) { e.preventDefault(); }
        """.trimIndent())
        assertFalse(AiuiProject.hasWechatMethodsWrapper(page))
        org.junit.Assert.assertNull(AiuiProject.validateInkContent(page))
    }

    @Test
    fun `注释里提到 methods 包裹不得误杀`() {
        val page = sfc.format("""
          // 不要写 methods: { tick(){} }，ink 不认
          /* methods: { foo(){} } */
        """.trimIndent())
        assertFalse(AiuiProject.hasWechatMethodsWrapper(page))
    }

    @Test
    fun `字符串文案里的 methods 包裹不得误杀`() {
        val page = sfc.format("""
          , tip: "methods: { a(){} } 只是文案"
        """.trimIndent())
        assertFalse(AiuiProject.hasWechatMethodsWrapper(page))
    }

    @Test
    fun `带空格与换行的变体也必须被拦`() {
        assertTrue(AiuiProject.hasWechatMethodsWrapper("methods \n : \n { tick() {} }"))
    }

    @Test
    fun `合法的 data 字段 methods 计数不得误杀（后面不是花括号）`() {
        val page = sfc.format("""
          , methodsCount: 3
        """.trimIndent())
        assertFalse(AiuiProject.hasWechatMethodsWrapper(page))
    }

    @Test
    fun `调用未定义的 this 方法必须被拦且提示补定义`() {
        // 事故复刻：handleKey 里 this.enter()，但对象里没有 enter() 定义
        val page = """
            <script def>{}</script>
            <script setup>
            export default {
              data: {},
              handleKey(k) { if (k === 'enter') this.enter(); }
            }
            </script>
            <page><text>x</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """.trimIndent()
        val err = AiuiProject.validateInkContent(page)
        assertTrue(err != null)
        assertTrue(err!!.contains("enter"))
        assertTrue(err.contains("没有定义"))
    }

    @Test
    fun `已定义的方法与内置 setData 不得误杀`() {
        val page = """
            <script def>{}</script>
            <script setup>
            export default {
              data: {},
              onLoad() { this.enter(); this.tick(); },
              enter() { this.setData({ v: 1 }); },
              tick() { this.setData({ v: 2 }); }
            }
            </script>
            <page><text>x</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """.trimIndent()
        assertTrue(AiuiProject.undefinedThisMethods(page).isEmpty())
        org.junit.Assert.assertNull(AiuiProject.validateInkContent(page))
    }

    @Test
    fun `注释和字符串里的 this-调用不得误杀`() {
        val page = """
            <script def>{}</script>
            <script setup>
            export default {
              data: { tip: 'this.ghost() 只是文案' },
              onLoad() { /* this.ghost(); */ this.setData({ v: 1 }); }
            }
            </script>
            <page><text>x</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """.trimIndent()
        assertTrue(AiuiProject.undefinedThisMethods(page).isEmpty())
    }

    @Test
    fun `new Date 假时钟必须被拦但 Date-now 放行`() {
        val base = """
            <script def>{}</script>
            <script setup>
            export default {
              data: {},
              onLoad() { %s }
            }
            </script>
            <page><text>x</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """
        val bad = base.format("var d = new Date(); this.setData({ t: d.getHours() });")
        val err = AiuiProject.validateInkContent(bad)
        assertTrue(err != null)
        assertTrue(err!!.contains("get_current_time"))
        // Date.now() 用于节流/双击时间窗，合法
        val good = base.format("this._at = Date.now();")
        org.junit.Assert.assertNull(AiuiProject.validateInkContent(good))
    }

    @Test
    fun `注释和字符串里的 new Date 不得误杀`() {
        val page = """
            <script def>{}</script>
            <script setup>
            export default {
              data: { tip: '不要用 new Date() 取时间' },
              onLoad() { /* new Date() 是假时钟 */ this.setData({ v: 1 }); }
            }
            </script>
            <page><text>x</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """.trimIndent()
        assertFalse(AiuiProject.hasLocalDateClock(page))
    }

    @Test
    fun `回归——官方无 methods 包裹的写法始终放行`() {
        val officialLike = """
            <script def>
            {"navigationBarTitleText":"官方"}
            </script>
            <script setup>
            import wx from 'wx';
            export default {
              data: {},
              onLoad() { this.init(); },
              init() { this.timer = setInterval(() => this.tick(), 33); },
              tick() { this.setData({ n: 1 }); }
            }
            </script>
            <page><text>{{n}}</text></page>
            <style>page { width: 450px; height: 360px; background-color: #000000FF; }</style>
        """.trimIndent()
        org.junit.Assert.assertNull(AiuiProject.validateInkContent(officialLike))
    }
}
