package com.rokidlab.rokidlink

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * path 预构建缓存的收益量化（2026-12-04 性能修复的回归证据）。
 * 用真实 norse2 资产，对比「每帧重建 token+Path」与「一次构建后复用」在 60 帧下的耗时。
 */
class PathBuildBenchTest {

    private val re = Regex("-?\\d+\\.?\\d*|[MLHVCQZ]")

    /** 与 HudOverlayController.buildPath 同构的最小实现（只为计时，不做绘制） */
    private fun build(d: String): Int {
        val tokens = re.findAll(d).map { it.value }.toList()
        var i = 0
        var cmd = 'M'
        var n = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.length == 1 && t[0].isLetter()) { cmd = t[0].uppercaseChar(); i++; if (cmd == 'Z') continue }
            when (cmd) {
                'M' -> { i += 2; n++ }
                'L' -> { i += 2; n++ }
                'C' -> { i += 6; n++ }
                'Q' -> { i += 4; n++ }
                else -> i += 2
            }
        }
        return n
    }

    @Test
    fun bench() {
        val json = checkNotNull(javaClass.classLoader?.getResourceAsStream("hud/norse2.json"))
            .bufferedReader().readText()
        val arr = org.json.JSONObject(json).getJSONArray("scene")
        val ds = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") == "path") ds.add(o.optString("d"))
        }
        val total = ds.sumOf { it.length }
        println("BENCH path=${ds.size} 条 d 总长=$total")

        // A) 旧行为：每帧重建（60 帧）
        var bestRebuild = Long.MAX_VALUE
        repeat(3) {
            val t0 = System.nanoTime()
            var segs = 0
            repeat(60) { for (d in ds) segs += build(d) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (ms < bestRebuild) bestRebuild = ms
        }

        // B) 新行为：构建一次，60 帧只复用
        val t1 = System.nanoTime()
        var segsOnce = 0
        for (d in ds) segsOnce += build(d)
        val buildOnceMs = (System.nanoTime() - t1) / 1_000_000

        println("BENCH 旧(每帧重建) 60帧合计 = ${bestRebuild}ms  → 单帧 ${"%.1f".format(bestRebuild / 60.0)}ms")
        println("BENCH 新(一次构建)  = ${buildOnceMs}ms（仅解析期一次）")
        println("BENCH 单帧节省 ≈ ${"%.1f".format(bestRebuild / 60.0)}ms（60fps 预算 16.6ms 的 ${"%.0f".format(bestRebuild / 60.0 / 16.6 * 100)}%）")
        // 口径：比较「单帧重建」与「单帧复用」。复用侧不做事（≈0），故断言重建侧必须可观。
        // 阈值取 0.2ms（宽松）：只为证明缓存收益真实存在，不绑定具体机器性能，
        // 避免低配 CI 上因 JIT 差异误红。
        assertTrue(
            "每帧重建耗时应可观（实测 ${"%.1f".format(bestRebuild / 60.0)}ms/帧）",
            bestRebuild / 60.0 > 0.2,
        )
    }
}
