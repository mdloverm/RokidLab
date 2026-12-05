package com.rokidlab.phone.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v4 能力缺口探针语料（2026-12-04，docs/hud-dsl-v4-gaps.md 的证据底座）。
 *
 * 方法：把用户抱怨的典型意图（动态特效/景色/动物/表盘）各写一版「v3 的最强实现」，
 * 全部走真实 [HudDsl.parse] 压测，采集表达成本（展开元素数 / JSON 字符 / expr 数）。
 * 成本异常高的意图 = v3 表达力缺口的量化证据；解析直接拒绝的 = 硬墙。
 * 语料是活文档：真实使用中模型翻车的场景应持续补进来（闭环积累）。
 *
 * ⚠️ 单测 org.json HashMap 键序无契约：断言只走解析产物与护栏数字。
 */
class HudDslV4GapProbeTest {

    private data class Probe(val intent: String, val json: String)

    private val probes = listOf(
        Probe(
            "P1 表盘基线（时钟+电量弧+日期）",
            """{"v":1,"bg":{"scanline":0.06},"scene":[
                {"type":"arc","x":-40,"y":-160,"r":90,"start":-90,"sweep":120,"stroke":2},
                {"type":"arc","x":-40,"y":-160,"r":90,"start":-90,"stroke":3,"bind":{"key":"battery_glass","as":"sweep"}},
                {"type":"text","x":0,"y":-30,"size":44,"font":"bold","bind":{"key":"clock_hm","as":"text"}},
                {"type":"text","x":0,"y":30,"size":16,"stroke":2,"bind":{"key":"date_short","as":"text"}}
            ]}""",
        ),
        Probe(
            "P2 数字雨（40 列下落字符）",
            """{"v":1,"scene":[
                {"type":"repeat","mode":"grid","n":40,"x":-210,"y":-290,"cols":8,"dx":60,"dy":180,
                 "body":[{"type":"text","content":"{expr:floor(r01(i)*10)}","x":"p.x","y":"p.y","size":14,
                          "stroke":2,"anim":{"type":"fall","speed":130}}]}
            ]}""",
        ),
        Probe(
            "P3 山景剪影（渐变天幕+太阳呼吸+三层山脊）",
            """{"v":1,"scene":[
                {"type":"rect","x":0,"y":-190,"w":480,"h":280,"grad":{"from":"1","to":"3","angle":90}},
                {"type":"circle","x":130,"y":-120,"r":38,"glow":8,"anim":{"type":"pulse","period":6,"amp":0.1}},
                {"type":"polygon","x":0,"y":80,"pts":"-240,0 -150,-95 -40,0","stroke":2,"fillInk":1},
                {"type":"polygon","x":60,"y":110,"pts":"-120,0 0,-110 120,0","stroke":3,"fillInk":2},
                {"type":"polygon","x":180,"y":90,"pts":"-80,0 30,-70 140,0","stroke":2,"fillInk":1},
                {"type":"line","x":-240,"y":170,"x2":240,"y2":170,"stroke":2}
            ]}""",
        ),
        Probe(
            "P4 烟花（环阵一次性爆炸+重力弧线）",
            """{"v":1,"scene":[
                {"type":"repeat","mode":"ring","n":20,"x":0,"y":-80,"r":8,"from":0,"to":360,
                 "body":[{"type":"dot","x":"expr:p.x+cos(p.ang)*60*t","y":"expr:p.y+sin(p.ang)*60*t+pow(t,2)*30",
                          "r":2,"glow":2,"anim":{"type":"fade","period":3,"once":true}}]}
            ]}""",
        ),
        Probe(
            "P5 飞鸟群（宏+相位错峰扇翅）",
            """{"v":1,"macros":{"bird":[
                {"type":"line","x":-8,"y":0,"x2":"expr:-16+sin((t+p.ph)*6)*4","y2":"expr:-4-sin((t+p.ph)*6)*6","stroke":3},
                {"type":"line","x":8,"y":0,"x2":"expr:16-sin((t+p.ph)*6)*4","y2":"expr:-4-sin((t+p.ph)*6)*6","stroke":3}
            ]},"scene":[
                {"type":"use","use":"bird","x":-40,"y":-120,"p":{"ph":0}},
                {"type":"use","use":"bird","x":0,"y":-140,"p":{"ph":1.2}},
                {"type":"use","use":"bird","x":40,"y":-115,"p":{"ph":2.4}}
            ]}""",
        ),
        Probe(
            "P6 奔跑的狼（静剪影+四腿摆+身bob——无关节表达的极限近似）",
            """{"v":1,"scene":[
                {"type":"path","x":-50,"y":110,"d":"M-70,-8 C-45,-28 5,-30 25,-16 C45,-6 58,-10 66,-22 L66,-6 C48,6 -20,10 -70,0 Z","stroke":3,"fillInk":2},
                {"type":"line","x":-52,"y":128,"x2":"expr:-52+sin(t*9)*4","y2":"expr:150-sin(t*9)*8","stroke":2},
                {"type":"line","x":-30,"y":128,"x2":"expr:-30-sin(t*9)*4","y2":"expr:150+sin(t*9)*8","stroke":2},
                {"type":"line","x":6,"y":126,"x2":"expr:6+sin(t*9+3)*4","y2":"expr:150-sin(t*9+3)*8","stroke":2},
                {"type":"line","x":28,"y":126,"x2":"expr:28-sin(t*9+3)*4","y2":"expr:150+sin(t*9+3)*8","stroke":2},
                {"type":"line","x":64,"y":-16,"x2":"expr:78+sin(t*5)*8","y2":"expr:-20-sin(t*5)*10","stroke":2}
            ]}""",
        ),
        Probe(
            "P7 海浪（三层相位错峰起伏——无水平行波原语的近似）",
            """{"v":1,"scene":[
                {"type":"path","x":0,"y":"expr:150+sin(t*1.2)*6","d":"M-240,0 C-160,-18 -80,18 0,0 C80,-18 160,18 240,0","stroke":2},
                {"type":"path","x":0,"y":"expr:190+sin(t*1.2+2)*8","d":"M-240,0 C-160,-22 -80,22 0,0 C80,-22 160,22 240,0","stroke":2,"fillInk":1},
                {"type":"path","x":0,"y":"expr:230+sin(t*1.2+4)*10","d":"M-240,0 C-160,-26 -80,26 0,0 C80,-26 160,26 240,0","stroke":3,"fillInk":2}
            ]}""",
        ),
        Probe(
            "P8 星空闪烁（48 星网格——expr 元素预算压线的极限版：随机半径+整体呼吸）",
            """{"v":1,"scene":[
                {"type":"repeat","mode":"grid","n":48,"x":-217,"y":-296,"cols":8,"dx":62,"dy":58,
                 "body":[{"type":"dot","x":"p.x","y":"p.y","r":"expr:1+r01(i)*1.5","glow":2,
                          "anim":{"type":"pulse","period":4,"amp":0.6}}]}
            ]}""",
        ),
        Probe(
            "P9 篝火（火舌呼吸+火星上飘）",
            """{"v":1,"scene":[
                {"type":"polygon","x":0,"y":120,"pts":"0,-70 26,-18 12,10 -14,8 -28,-14","stroke":3,"fillInk":3,
                 "anim":{"type":"pulse","period":1.4,"amp":0.25}},
                {"type":"polygon","x":0,"y":130,"pts":"0,-40 18,-10 0,8 -18,-10","stroke":2,"fillInk":1,
                 "anim":{"type":"pulse","period":0.9,"amp":0.35}},
                {"type":"line","x":-30,"y":170,"x2":30,"y2":170,"stroke":3,"width":6},
                {"type":"repeat","mode":"line","n":10,"x":-24,"y":160,"x2":24,"y2":160,
                 "body":[{"type":"dot","x":"p.x","y":"p.y","r":1.5,"glow":1,
                          "anim":{"type":"fall","speed":-70,"period":2}}]}
            ]}""",
        ),
        Probe(
            "P10 数字人矢量脸（mouth 绑定——已有能力对照）",
            """{"v":1,"scene":[
                {"type":"circle","x":0,"y":-40,"r":90,"stroke":2},
                {"type":"dot","x":-30,"y":-70,"r":5},
                {"type":"dot","x":30,"y":-70,"r":5},
                {"type":"circle","x":0,"y":0,"rx":22,"ry":"expr:1+v/12","stroke":3,
                 "bind":{"key":"mouth","as":"offset","max":100,"amp":1}}
            ]}""",
        ),
        Probe(
            "P11 天气联动背景（ext 数据驱动的极限：背景只能静态，天况/温度仅文本可见）",
            """{"v":1,"scene":[
                {"type":"rect","x":0,"y":-190,"w":480,"h":280,"stroke":1,"fillInk":0},
                {"type":"text","x":0,"y":-190,"size":18,"stroke":2,"bind":{"key":"ext.cond","as":"text"}},
                {"type":"text","x":0,"y":120,"size":20,"stroke":3,"bind":{"key":"ext.temp","as":"text","format":"{v}°C"}}
            ]}""",
        ),
        Probe(
            "P12 星空闪烁 p.r 版（G3-lite 收益：48 星零 expr + 逐星相位，与 P8 同星数对照）",
            """{"v":1,"scene":[
                {"type":"repeat","mode":"grid","n":48,"x":-217,"y":-296,"cols":8,"dx":62,"dy":58,
                 "body":[{"type":"dot","x":"p.x","y":"p.y","r":1.8,"glow":2,"opacity":0.9,
                          "anim":{"type":"pulse","period":4,"amp":0.7,"phase":"p.r360"}}]}
            ]}""",
        ),
        Probe(
            "P13 海浪行波 drift 版（G4 收益：fall.dir 任意向——波形整体平移循环，与 P7 手拼对照）",
            """{"v":1,"scene":[
                {"type":"path","x":0,"y":150,
                 "d":"M-800,0 Q-700,-14 -600,0 Q-500,-14 -400,0 Q-300,-14 -200,0 Q-100,-14 0,0 Q100,-14 200,0 Q300,-14 400,0 Q500,-14 600,0 Q700,-14 800,0",
                 "stroke":2,"anim":{"type":"fall","dir":0,"speed":40}},
                {"type":"path","x":0,"y":200,
                 "d":"M-800,0 Q-700,-18 -600,0 Q-500,-18 -400,0 Q-300,-18 -200,0 Q-100,-18 0,0 Q100,-18 200,0 Q300,-18 400,0 Q500,-18 600,0 Q700,-18 800,0",
                 "stroke":2,"fillInk":1,"anim":{"type":"fall","dir":180,"speed":28}}
            ]}""",
        ),
    )

    private fun parseOf(p: Probe): HudDsl.Scene = HudDsl.parse(p.json)

    // ── 台账：全部探针必须能被 v3 表达（含妥协），且护栏内可容纳 ──

    @Test
    fun `全部探针可解析且护栏内可容纳`() {
        for (p in probes) {
            val scene = try {
                parseOf(p)
            } catch (e: IllegalArgumentException) {
                // ⚠️ 不能用 Assert.fail()：它返回 void（Unit），try 表达式类型会被提升成 Any
                throw AssertionError("探针「${p.intent}」解析被拒（缺口比预期更硬）：${e.message}")
            }
            val exprCount = scene.elements.count { it.exprs.isNotEmpty() }
            val animCount = scene.elements.sumOf { it.anims.size }
            assertTrue(
                "「${p.intent}」展开元素 ${scene.elements.size} 超 256 护栏",
                scene.elements.size <= HudDsl.MAX_ELEMENTS,
            )
            assertTrue(
                "「${p.intent}」动画实例 $animCount 超 48 护栏",
                animCount <= HudDsl.MAX_ANIMS,
            )
            assertTrue(
                "「${p.intent}」JSON ${p.json.length} 字符超 32000 护栏",
                p.json.length <= HudDsl.MAX_JSON_CHARS,
            )
            // 台账输出（进测试报告 system-out，供 hud-dsl-v4-gaps.md 引用）
            println(
                "PROBE|${p.intent}|elements=${scene.elements.size}|anims=$animCount|" +
                    "exprs=$exprCount|chars=${p.json.length}",
            )
        }
    }

    // ── 硬墙：故意顶爆护栏，钉住拒绝行为（v4 证据） ──────────────

    @Test
    fun `星空逐星随机闪烁顶爆 expr 预算被拒`() {
        // 64 星每颗 1 个 expr（随机闪烁）→ 含表达式的元素 64 > 全场景 48 上限。
        // 语义上「逐元素独立随机动画」是氛围类场景的刚需，v3 只能退化成整体呼吸（见 P8）。
        // G3-lite（p.r 实例伪随机）落地后此墙只对「需要每帧变化的随机」成立——
        // 静态随机（大小/亮度/相位）走 p.r 零 expr（见 P12 与下方收益验证）。
        val json = """{"v":1,"scene":[
            {"type":"repeat","mode":"grid","n":64,"x":-217,"y":-296,"cols":8,"dx":62,"dy":58,
             "body":[{"type":"dot","x":"p.x","y":"p.y","r":"expr:1+r01(i)*1.5","glow":2,
                      "opacity":"expr:0.2+0.8*r01(i*7+floor(t*2))"}]}
        ]}"""
        try {
            HudDsl.parse(json)
            fail("expr 预算墙未生效：64 元素带 expr 竟被接受")
        } catch (e: IllegalArgumentException) {
            assertTrue("拒绝原因应指向表达式数量：${e.message}", e.message!!.contains("表达式"))
        }
    }

    // ── G3-lite 收益验证：p.r 实例伪随机（2026-12-04，仅 Lab 单端） ──────────

    /** 与 HudDsl.paramRand 同源的参考实现（StrictMath 保证跨平台一致） */
    private fun rand(i: Int, salt: Int): Double {
        val x = StrictMath.sin((i + 1) * 12.9898 + salt * 78.233) * 43758.5453
        return (x - StrictMath.floor(x)).coerceIn(0.0, 0.999999)
    }

    @Test
    fun `P12 收益 - p r 版星空零 expr 且逐星相位各异`() {
        val scene = parseOf(probes.last { it.intent.startsWith("P12") })
        assertEquals("48 星", 48, scene.elements.size)
        assertEquals("expr 元素数 = 0（P8 同星数要烧 48 个 expr）", 0, scene.elements.count { it.exprs.isNotEmpty() })
        val phases = scene.elements.map { it.anims[0].phase }
        assertTrue("逐星相位应有充分差异（伪随机分布）", phases.distinct().size >= 40)
        phases.forEachIndexed { i, ph ->
            assertTrue("相位 $i 越界: $ph", ph in 0f..360f)
            assertEquals("相位=确定性随机", (rand(i, 1) * 360.0).toFloat(), ph, 0.01f)
        }
    }

    @Test
    fun `p r 跨解析确定性 - 同 JSON 两次解析数值一致`() {
        val json = """{"v":1,"scene":[
            {"type":"repeat","mode":"grid","n":8,"cols":4,"dx":30,"dy":30,
             "body":[{"type":"dot","x":"p.x","y":"p.y","r":"p.r"}]}
        ]}"""
        val a = HudDsl.parse(json).elements.map { it.r }
        val b = HudDsl.parse(json).elements.map { it.r }
        assertEquals("两次解析完全一致（spec 前提）", a, b)
        a.forEach { assertTrue("r 落在 [0,1)：$it", it in 0f..1f) }
    }

    @Test
    fun `P13 收益 - 海浪行波零 expr 且双向 drift`() {
        val scene = parseOf(probes.last { it.intent.startsWith("P13") })
        assertEquals("两层波形", 2, scene.elements.size)
        assertEquals("expr 元素数 = 0（P7 同意图烧 3 个 expr）", 0, scene.elements.count { it.exprs.isNotEmpty() })
        assertEquals("第一层向右行波（dir=0）", 0f, scene.elements[0].anims[0].dir, 1e-4f)
        assertEquals("第二层向左行波（dir=180，反向层叠）", 180f, scene.elements[1].anims[0].dir, 1e-4f)
    }
}
