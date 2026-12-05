package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * repeat 程序化展开原语（2026-11-20 DSL 能力升级）：少量 DSL 生成密集阵列。
 *
 * 评测痛点：原 DSL 有图元/动画/宏/表达式，唯独没有「循环」——AI 生成密集视觉
 * （电路节点环、走线阵列、网格）必须手写每个坐标，瞬间撞 MAX_ELEMENTS=256。
 * repeat 在展开期把 body 模板迭代 n 次，每轮注入 p.i/p.t/p.ang/p.x/p.y/col/row，
 * 复用宏参数替换 + expand，双端同源（眼镜端 HudOverlayController.expandRepeat）。
 *
 * 坐标语义：repeat.x/y = 相对区域中心的偏移（同普通元素）；body 必须显式
 * 写 "x":"p.x","y":"p.y" 才能落到阵列点——substParams 把偏移注入元素 x/y，
 * 由 parseEl 加 base，偏移只算一次（dx/dy 不再累加 px/py）。
 */
class HudRepeatDslTest {

    private fun parseScene(sceneJson: String): HudDsl.Scene =
        HudDsl.parse("""{"v":1,"scene":[$sceneJson]}""")

    private val dotBody = """{"type":"dot","x":"p.x","y":"p.y","r":1.5}"""

    // ── 1. ring：n 个均分点落在圆周 ──
    @Test
    fun `ring 展开 n 个均分点落在圆周`() {
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":4,"x":0,"y":0,"r":40,"from":0,"to":360,"body":[$dotBody]}""",
        )
        assertEquals("4 个点", 4, scene.elements.size)
        // from=0,to=360,n=4 → t=0,1/3,2/3,1 → 角度 0/120/240/360
        val expectedAngles = listOf(0.0, 120.0, 240.0, 360.0)
        scene.elements.forEachIndexed { i, el ->
            val a = Math.toRadians(expectedAngles[i])
            assertEquals("点$i x = 240 + 40cos", 240f + (40 * cos(a)).toFloat(), el.x, 0.01f)
            assertEquals("点$i y = 320 + 40sin", 320f + (40 * sin(a)).toFloat(), el.y, 0.01f)
        }
    }

    @Test
    fun `ring 起点偏移 x y 生效`() {
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":4,"x":-100,"y":50,"r":40,"from":0,"to":270,"body":[$dotBody]}""",
        )
        // t=0 → 角度 0 → (240-100+40, 320+50+0)
        assertEquals(180f, scene.elements[0].x, 0.01f)
        assertEquals(370f, scene.elements[0].y, 0.01f)
    }

    // ── 2. line：从 x/y 到 x2/y2 线性均分 ──
    @Test
    fun `line 线性均分且首尾对齐`() {
        val scene = parseScene(
            """{"type":"repeat","mode":"line","n":5,"x":0,"y":0,"x2":80,"y2":40,"body":[$dotBody]}""",
        )
        assertEquals(5, scene.elements.size)
        assertEquals(240f, scene.elements[0].x, 0.01f)      // t=0 → (240,320)
        assertEquals(320f, scene.elements[0].y, 0.01f)
        assertEquals(320f, scene.elements[4].x, 0.01f)      // t=1 → (240+80,320+40)
        assertEquals(360f, scene.elements[4].y, 0.01f)
        assertEquals(260f, scene.elements[1].x, 0.01f)      // t=0.25 → +20
        assertEquals(330f, scene.elements[1].y, 0.01f)      // +10
    }

    // ── 3. grid：cols 列 × 自动行，dx/dy 步长 ──
    @Test
    fun `grid 按列换行展开`() {
        val scene = parseScene(
            """{"type":"repeat","mode":"grid","n":6,"x":0,"y":0,"cols":3,"dx":20,"dy":30,"body":[$dotBody]}""",
        )
        assertEquals(6, scene.elements.size)
        // i=0..2 → col 0,1,2 row0；i=3..5 → col 0,1,2 row1
        assertEquals(240f, scene.elements[0].x, 0.01f)
        assertEquals(280f, scene.elements[2].x, 0.01f)      // col2 → +40
        assertEquals(320f, scene.elements[2].y, 0.01f)
        assertEquals(240f, scene.elements[3].x, 0.01f)      // row1 col0 → x 归零
        assertEquals(350f, scene.elements[3].y, 0.01f)      // row1 → +30
    }

    // ── 4. p.* 注入：i/t/ang/col/row 进 opacity 表达式 ──
    @Test
    fun `循环参数可进 expr 驱动渐变`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":2,"opacity":"expr:0.2+0.8*p.t"}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":3,"r":30,"from":0,"to":90,"body":[$body]}""",
        )
        assertEquals(3, scene.elements.size)
        val env = FloatArray(7)
        fun opAt(i: Int) = HudExpr.eval(scene.elements[i].exprs["opacity"]!!, env)
        assertEquals(0.2f, opAt(0), 1e-3f)      // t=0
        assertEquals(0.6f, opAt(1), 1e-3f)      // t=0.5
        assertEquals(1.0f, opAt(2), 1e-3f)      // t=1
    }

    @Test
    fun `ang 参数注入环上每点角度`() {
        val body = """{"type":"line","x":"p.x","y":"p.y","x2":"expr:p.x+10*cos(p.ang)","y2":"expr:p.y+10*sin(p.ang)"}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":4,"r":50,"from":0,"to":270,"body":[$body]}""",
        )
        assertTrue("带表达式的 4 条辐射线展开成功", scene.elements.size == 4)
        assertTrue("x2 有表达式", scene.elements[0].exprs.containsKey("x2"))
    }

    // ── 5. 多元素 body：一轮展开多个图元 ──
    @Test
    fun `body 多元素按轮次连续展开`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":1},{"type":"circle","x":"p.x","y":"p.y","r":6}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":3,"r":30,"body":[$body]}""",
        )
        assertEquals("3 轮 × 2 元素 = 6", 6, scene.elements.size)
        assertEquals("dot", scene.elements[0].type)
        assertEquals("circle", scene.elements[1].type)
        assertEquals("dot", scene.elements[2].type)
    }

    // ── 6. 护栏：n / body / 展开总数 / 嵌套 ──
    @Test
    fun `n 超上限拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":65,"body":[$dotBody]}""")
        }
    }

    @Test
    fun `n 为 0 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":0,"body":[$dotBody]}""")
        }
    }

    @Test
    fun `body 超上限拒绝`() {
        val nine = (1..9).joinToString(",") { """{"type":"dot","x":"p.x","y":"p.y"}""" }
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":2,"body":[$nine]}""")
        }
    }

    @Test
    fun `未知 mode 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":4,"mode":"spiral","body":[$dotBody]}""")
        }
    }

    @Test
    fun `缺 body 拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":4}""")
        }
    }

    @Test
    fun `repeat 嵌套拒绝（深度护栏）`() {
        val inner = """{"type":"repeat","n":2,"body":[$dotBody]}"""
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":2,"body":[$inner]}""")
        }
    }

    @Test
    fun `展开后超 MAX_ELEMENTS 拒绝`() {
        // n=64 × body=8 = 512 > 256 兜底护栏
        val eight = (1..8).joinToString(",") { """{"type":"dot","x":"p.x","y":"p.y"}""" }
        assertThrows(IllegalArgumentException::class.java) {
            parseScene("""{"type":"repeat","n":64,"body":[$eight]}""")
        }
    }

    // ── 7. 回归：老主题零影响（无 repeat 的场景行为不变）──
    @Test
    fun `无 repeat 场景解析不变（回归）`() {
        val scene = parseScene("""{"type":"dot","x":10,"y":20,"r":3}""")
        assertEquals(1, scene.elements.size)
        assertEquals(250f, scene.elements[0].x, 0.01f)
        assertEquals(340f, scene.elements[0].y, 0.01f)
    }

    // ── 8. v4 实验：p.r / p.r360 实例级确定性伪随机（2026-12-04，仅 Lab 单端）──
    // 展开期把 scope 注入的随机值替换成具体数值 → 零 expr 预算消耗；
    // StrictMath sin-hash 按实例索引播种，跨 JVM/跨实现一致（将来进 spec 的前提）。

    /** 与 HudDsl.paramRand 同源的参考实现 */
    private fun rand(i: Int, salt: Int): Double {
        val x = StrictMath.sin((i + 1) * 12.9898 + salt * 78.233) * 43758.5453
        return (x - StrictMath.floor(x)).coerceIn(0.0, 0.999999)
    }

    @Test
    fun `p r 展开期替换为逐实例随机且零 expr`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":"p.r","opacity":"p.r"}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"grid","n":8,"cols":4,"dx":30,"dy":30,"body":[$body]}""",
        )
        assertEquals(8, scene.elements.size)
        scene.elements.forEachIndexed { i, el ->
            assertTrue("实例$i 不应消耗 expr 预算（有 ${el.exprs.size} 个）", el.exprs.isEmpty())
            assertEquals("r=实例随机", rand(i, 0).toFloat(), el.r, 0.01f)
            assertEquals("opacity=实例随机", rand(i, 0).toFloat(), el.opacity, 0.01f)
        }
    }

    @Test
    fun `p r360 注入 anim phase 逐星相位`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":2,
            "anim":{"type":"pulse","period":4,"amp":0.7,"phase":"p.r360"}}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"grid","n":6,"cols":3,"dx":40,"dy":40,"body":[$body]}""",
        )
        val phases = scene.elements.map { it.anims[0].phase }
        assertTrue("相位应充分分散", phases.distinct().size >= 5)
        phases.forEachIndexed { i, ph ->
            assertEquals("相位=确定性随机×360", (rand(i, 1) * 360.0).toFloat(), ph, 0.01f)
        }
    }

    @Test
    fun `p r 可进 expr 子串替换（数值域仍按数字展开）`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":"expr:p.r*3+1"}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":4,"r":30,"body":[$body]}""",
        )
        val env = FloatArray(7)
        scene.elements.forEachIndexed { i, el ->
            val v = HudExpr.eval(el.exprs["r"]!!, env)
            assertEquals("expr 内 p.r 被替换为实例随机", rand(i, 0).toFloat() * 3f + 1f, v, 0.01f)
        }
    }

    @Test
    fun `p r 与 p r360 相互独立（双路 salt）`() {
        val body = """{"type":"dot","x":"p.x","y":"p.y","r":"p.r","opacity":"expr:p.r360/360"}"""
        val scene = parseScene(
            """{"type":"repeat","mode":"ring","n":6,"r":30,"body":[$body]}""",
        )
        scene.elements.forEachIndexed { i, el ->
            assertEquals("r 走 salt=0", rand(i, 0).toFloat(), el.r, 0.01f)
            val op = HudExpr.eval(el.exprs["opacity"]!!, FloatArray(7))
            assertEquals("opacity 走 salt=1 独立随机", rand(i, 1).toFloat(), op, 0.01f)
        }
    }

    @Test
    fun `宏参数与 p r 的优先级 - 显式传参覆盖随机 不传吃实例随机`() {
        // 行为钉子：p.r/p.r360 用 putIfAbsent 注入——不遮蔽外层同名宏参数。
        // use 显式传 p.r → 参数化覆盖（可按需关闭随机）；不传 → 实例随机生效。
        val json = """{"v":1,"macros":{"m":[
            {"type":"repeat","n":2,"mode":"ring","r":30,
             "body":[{"type":"dot","x":"p.x","y":"p.y","r":"p.r"}]}
        ]},"scene":[{"type":"use","use":"m","p":{"r":0.5}},{"type":"use","use":"m","x":60}]}"""
        val scene = HudDsl.parse(json)
        assertEquals(4, scene.elements.size)
        // 前 2 个：显式传参覆盖
        scene.elements.take(2).forEach { assertEquals("显式 p.r=0.5 覆盖随机", 0.5f, it.r, 0.001f) }
        // 后 2 个：未传参 → 实例随机（两个实例互不相同）
        val r2 = scene.elements[2].r
        val r3 = scene.elements[3].r
        assertEquals("实例随机=确定性 seed", rand(0, 0).toFloat(), r2, 0.01f)
        assertEquals("实例随机=确定性 seed", rand(1, 0).toFloat(), r3, 0.01f)
        assertTrue("两实例随机应不同", r2 != r3)
    }
}
