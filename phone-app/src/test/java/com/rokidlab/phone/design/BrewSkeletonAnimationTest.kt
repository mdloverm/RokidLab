package com.rokidlab.phone.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 骨架屏动画纪律（2026-12-18 插件中心「割裂感」修复）。
 *
 * 背景：旧版 [BrewSkeletonLine] **每条线各自**起一个 `rememberInfiniteTransition`，
 * 一张卡 3 条线 + 6 张卡 = 18 个独立无限动画，各自带自己的起始相位 ⇒ 视觉上
 * 「每块砖头各自闪」，用户反馈的割裂感就是这么来的。
 *
 * 现在：呼吸 alpha 由 [rememberSkeletonPulse] 算一次、整组往下传 ⇒ 同起同落。
 * 本测试守住「不再出现行内自建 transition」这条不变式。
 */
class BrewSkeletonAnimationTest {

    @Test
    fun `skeleton lines must not each create their own infinite transition`() {
        val src = File(findSourceSet(), "java/com/rokidlab/phone/design/DesignComponents.kt")
            .readText(Charsets.UTF_8)
        val lineStart = src.indexOf("internal fun BrewSkeletonLine(")
        assertTrue("找不到 BrewSkeletonLine", lineStart >= 0)
        val lineEnd = src.indexOf("\n}", lineStart)
        assertTrue("找不到 BrewSkeletonLine 函数体结束", lineEnd > lineStart)
        val body = src.substring(lineStart, lineEnd)
        assertEquals(
            "骨架线不得自建 transition（会与兄弟线相位错开）",
            0,
            Regex("rememberInfiniteTransition").findAll(body).count(),
        )
        assertTrue("骨架线必须消费共享呼吸值", body.contains("rememberSkeletonPulse"))
    }

    @Test
    fun `skeleton card computes one shared pulse and passes it down`() {
        val src = File(findSourceSet(), "java/com/rokidlab/phone/design/DesignComponents.kt")
            .readText(Charsets.UTF_8)
        val cardStart = src.indexOf("internal fun BrewSkeletonCard(")
        assertTrue("找不到 BrewSkeletonCard", cardStart >= 0)
        val cardEnd = src.indexOf("\n}", cardStart)
        val body = src.substring(cardStart, cardEnd)
        assertEquals(
            "卡片不得自建 transition（共享值由 rememberSkeletonPulse 提供）",
            0,
            Regex("rememberInfiniteTransition").findAll(body).count(),
        )
        assertEquals(
            "卡片只算一次共享呼吸值",
            1,
            Regex("rememberSkeletonPulse\\(\\)").findAll(body).count(),
        )
        // 三条线都要拿到同一个 pulse
        assertEquals(
            "三条线都要传共享 pulse",
            3,
            Regex("pulse = pulse").findAll(body).count(),
        )
    }

    @Test
    fun `shared pulse helper owns the only transition`() {
        val src = File(findSourceSet(), "java/com/rokidlab/phone/design/DesignComponents.kt")
            .readText(Charsets.UTF_8)
        val helperStart = src.indexOf("internal fun rememberSkeletonPulse(")
        assertTrue("找不到 rememberSkeletonPulse", helperStart >= 0)
        val helperEnd = src.indexOf("\n}", helperStart)
        val body = src.substring(helperStart, helperEnd)
        assertEquals(
            "共享呼吸值里只允许一个 transition",
            1,
            Regex("rememberInfiniteTransition").findAll(body).count(),
        )
    }

    /** 定位 main 源码集根（与 DshPluginCenterSupportTest 同款路径策略）。 */
    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/design/DesignComponents.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
