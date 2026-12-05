package com.rokidlab.phone.ai

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ink 引擎资产**完整性哨兵**：防止升级 `@yodaos-pkg/ink` 时漏拷文件（P0）。
 *
 * 为什么值得一条测试：0.21 的引擎是一个**多文件引用链**——
 * `index.js` → `pkg/ink_web.js` → `snippets/<hash>/inline0.js` + `audio_worklet/host.js`，
 * 任何一环缺失都不会在编译期报错，症状是**真机上引擎静默起不来**（2026-09-24
 * 0.18 升级漏拷踩过一次）。宿主 WebView 只会收到一条加载失败，肉眼极难归因。
 *
 * 做法：不硬编码文件清单的"存在性"就完事，而是**解析引擎代码里实际引用的相对路径**，
 * 逐个断言对应文件在 assets 里存在——这样以后升级到 0.22/0.23，snippet 哈希变了、
 * 新增了子文件，测试自动跟着新引用走，不需要改测试。
 *
 * 已知**不**是运行时加载、无需存在的引用（升级时别被它们骗去补文件）：
 * - `pkg/ink_web.js` 顶部的 `/* @ts-self-types="./ink_web.d.ts" */` —— 仅 TS 工具消费；
 * - wasm-bindgen import 对象里的 `"./ink_web_bg.js"` 键 —— ES import map 键名，非文件加载
 *   （浏览器不支持 wasm 时的 JS fallback 才会用，本宿主 WebView 95 支持 wasm）。
 */
class AiuiInkAssetIntegrityTest {

    /** 引擎资产根目录（单测工作目录可能是 phone-app 模块或仓库根，两个候选都试） */
    private fun inkDir(): File {
        val candidates = listOf(
            File("../RokidLink/src/main/assets/ink"),
            File("RokidLink/src/main/assets/ink"),
            File("src/main/assets/ink"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError(
                "找不到 ink 资产目录（试过 ${candidates.joinToString { it.path }}）。" +
                    "单测的工作目录变了，请更新这里 —— 不要因此删掉这条测试。"
            )
    }

    /** 从源码里抓形如 './xxx' 或 '../xxx' 的相对路径引用（字符串字面量） */
    private fun relativeRefs(source: String): Set<String> =
        Regex("""["']((?:\.\.?/)[A-Za-z0-9_\-./]+)["']""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toSet()

    /** 已知非运行时加载的引用（见类注释），不参与存在性断言 */
    private val nonRuntimeRefs = setOf("./ink_web.d.ts", "./ink_web_bg.js")

    private fun assertReferencedFilesExist(origin: String, source: String, baseDir: File) {
        val missing = relativeRefs(source)
            .filter { it !in nonRuntimeRefs }
            .mapNotNull { ref ->
                // 相对 origin 文件所在目录解析
                val target = File(baseDir, origin).resolveSibling(File(ref)).canonicalFile
                if (target.exists()) null else ref
            }
        assertTrue(
            "[$origin] 引用了 assets 里不存在的文件：$missing —— 引擎会在真机上静默加载失败。" +
                "缺的是官方文件就去 npm 包里补拷；是新增 snippet 子目录就按官方包结构建齐。",
            missing.isEmpty(),
        )
    }

    @Test
    fun `引擎引用链上每个相对路径在 assets 里都必须真实存在`() {
        val dir = inkDir()
        // ① 引擎入口 index.js：引用 ./env.js ./pkg/... ./audio/... 等
        assertReferencedFilesExist("index.js", File(dir, "index.js").readText(), dir)
        // ② wasm 胶水 pkg/ink_web.js：引用 ../env.js 与 ./snippets/<hash>/...
        assertReferencedFilesExist("pkg/ink_web.js", File(dir, "pkg/ink_web.js").readText(), dir)
        // ③ snippet 内的 audio worklet host（被 ② 引用，自己也要活着才能起 worklet）
        val awHost = File(dir, "pkg/snippets/ink-web-beedca1a631f32e0/src/audio_worklet/host.js")
        assertTrue("audio worklet host.js 缺失：0.21 起音频通道初始化依赖它", awHost.exists())
    }

    @Test
    fun `自研宿主胶水与引擎入口必须共存`() {
        val dir = inkDir()
        val required = listOf(
            "host.js",            // Lab 自研宿主层（maps/传感器/TTS/权限/工具桥）
            "index.html",         // 页面壳
            "lab-page-bridge.js", // 页面 realm 的 Lab 桥
            "env.js",             // 引擎环境垫片（①②都引用）
            "pkg/ink_web_bg.wasm",                    // 主 wasm
            "audio/ink_audio_worklet_processor_bg.wasm", // 音频 worklet wasm
        )
        val missing = required.filterNot { File(dir, it).exists() }
        assertTrue("ink 资产缺文件：$missing", missing.isEmpty())
    }

    @Test
    fun `NOTICE 版本戳必须标明 ink 版本`() {
        val notice = File(inkDir(), "NOTICE").readText()
        assertTrue(
            "NOTICE 必须含 @yodaos-pkg/ink@<版本> 行（升级时同步更新，真机归因时靠它对版本）",
            Regex("@yodaos-pkg/ink@[0-9]+\\.[0-9]+\\.[0-9]+").containsMatchIn(notice),
        )
    }
}
