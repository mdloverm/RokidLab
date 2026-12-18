package com.rokidlab.rokidlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 眼镜端 AiChannel 协议冒烟测试。
 *
 * 说明：AiChannel.kt 在 phone-app 与 RokidLink 各持一份同源副本
 * （phone-app 的 preBuild 有 checkAiChannelSynced 守护，双端逐字一致），
 * 完整的协议契约单测在 phone-app 的 AiChannelTest（17 用例）。
 * 本文件只做眼镜端核心解析路径的冒烟锁定，避免测试重复维护；
 * 眼镜端自身纯逻辑（非同源代码）请在此追加测试。
 */
class AiChannelProtocolTest {

    @Test
    fun `v1 tts_play roundtrip`() {
        val encoded = AiChannel.encodeTtsPlay("眼镜本地播报")
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "眼镜本地播报"), encoded)
        assertEquals("眼镜本地播报", AiChannel.decodeTtsPlay(encoded))
    }

    @Test
    fun `tts_play isFinal 第4字段：最终回复省略、过程话带 false`() {
        // 最终回复（默认/显式 true）：仍 3 字段，完全兼容旧载荷
        val finalEnc = AiChannel.encodeTtsPlay("最终回复")
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "最终回复"), finalEnc)
        assertEquals(true, AiChannel.decodeTtsPlayFinal(finalEnc))
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "最终回复"),
            AiChannel.encodeTtsPlay("最终回复", isFinal = true))

        // 过程话：4 字段带 "false"，文本解析不受影响，isFinal=false
        val interimEnc = AiChannel.encodeTtsPlay("资料查完了", isFinal = false)
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "资料查完了", "false"), interimEnc)
        assertEquals("资料查完了", AiChannel.decodeTtsPlay(interimEnc))
        assertEquals(false, AiChannel.decodeTtsPlayFinal(interimEnc))
    }

    @Test
    fun `decodeTtsPlayFinal 缺省与非法值一律按 true（兼容旧端）`() {
        // 旧载荷 2/3 字段、缺字段、非布尔 → 最终回复，保持原收尾行为
        assertEquals(true, AiChannel.decodeTtsPlayFinal(listOf(AiChannel.CMD_TTS_PLAY, "历史文本")))
        assertEquals(true, AiChannel.decodeTtsPlayFinal(listOf(AiChannel.CMD_TTS_PLAY, "1", "文本")))
        assertEquals(true, AiChannel.decodeTtsPlayFinal(emptyList()))
        assertEquals(true, AiChannel.decodeTtsPlayFinal(listOf(AiChannel.CMD_TTS_PLAY, "1", "文本", "garbage")))
        // 仅显式 "false" 才是过程话
        assertEquals(false, AiChannel.decodeTtsPlayFinal(listOf(AiChannel.CMD_TTS_PLAY, "1", "文本", "false")))
    }

    @Test
    fun `tts_play seq 第5字段：isFinal 占位、序号可解、旧载荷返回 null`() {
        // 最终回复 + seq：5 字段（第 4 字段占位 "true"，否则 seq 会错位）
        val finalSeq = AiChannel.encodeTtsPlay("最终回复", isFinal = true, seq = 7)
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "最终回复", "true", "7"), finalSeq)
        assertEquals("最终回复", AiChannel.decodeTtsPlay(finalSeq))
        assertEquals(true, AiChannel.decodeTtsPlayFinal(finalSeq))
        assertEquals(7, AiChannel.decodeTtsPlaySeq(finalSeq))

        // 过程话 + seq
        val interimSeq = AiChannel.encodeTtsPlay("资料查完了", isFinal = false, seq = 8)
        assertEquals(listOf(AiChannel.CMD_TTS_PLAY, "1", "资料查完了", "false", "8"), interimSeq)
        assertEquals(false, AiChannel.decodeTtsPlayFinal(interimSeq))
        assertEquals(8, AiChannel.decodeTtsPlaySeq(interimSeq))

        // 旧载荷（无第 5 字段）→ null，走旧去重回退
        assertNull(AiChannel.decodeTtsPlaySeq(AiChannel.encodeTtsPlay("旧载荷")))
        assertNull(AiChannel.decodeTtsPlaySeq(emptyList()))
    }

    @Test
    fun `v0 tts_play 历史文本与纯数字歧义兼容`() {
        // v0：[cmd, text]，无版本字段
        assertEquals("历史文本", AiChannel.decodeTtsPlay(listOf(AiChannel.CMD_TTS_PLAY, "历史文本")))
        // 文本恰为 "1"（size==2 恒按 v0 文本解析，不当作缺文本的 v1）
        assertEquals("1", AiChannel.decodeTtsPlay(listOf(AiChannel.CMD_TTS_PLAY, "1")))
    }

    @Test
    fun `非法或未知版本 tts_play 整体丢弃`() {
        assertNull(AiChannel.decodeTtsPlay(listOf(AiChannel.CMD_TTS_PLAY, "2", "text"))) // 未来版本
        assertNull(AiChannel.decodeTtsPlay(listOf(AiChannel.CMD_TTS_PLAY, "1", null))) // 文本缺失
        assertNull(AiChannel.decodeTtsPlay(listOf("other", "1", "text")))
        assertNull(AiChannel.decodeTtsPlay(emptyList()))
    }

    @Test
    fun `config 类通道 v1 与 v0 解析契约`() {
        assertEquals(
            AiChannel.AiConfigFields("https://a.b", "k", "m", AiChannel.AI_MODE_CUSTOM),
            AiChannel.decodeAiConfig(listOf(AiChannel.CMD_AI_CONFIG, "1", "https://a.b", "k", "m", "")),
        )
        // v0 key_config：[cmd, pkg...] 无版本字段
        assertEquals(
            AiChannel.KeyConfigFields("p1", "a1", "p2", "a2"),
            AiChannel.decodeKeyConfig(listOf(AiChannel.CMD_KEY_CONFIG, "p1", "a1", "p2", "a2")),
        )
        // v0 quiz：[cmd, "true"]
        assertEquals(true, AiChannel.decodeQuizConfig(listOf(AiChannel.CMD_QUIZ_ENABLED, "true")))
        // 未知版本全部拒绝
        assertNull(AiChannel.decodeAiConfig(listOf(AiChannel.CMD_AI_CONFIG, "9", "u", "k", "m", "c")))
    }

    @Test
    fun `v1 新增下行通道 roundtrip`() {
        // 眼镜端只需能解析出手机端下发的图片/跳转指令；边界矩阵在 phone-app 的 AiChannelTest
        assertEquals("192.168.1.23", AiChannel.decodeGlassesIp(AiChannel.encodeGlassesIp("192.168.1.23")))
        assertEquals(
            AiChannel.ShowImagePayload("BASE64JPEG", "一只猫", persist = false, animated = false),
            AiChannel.decodeShowImage(AiChannel.encodeShowImage("BASE64JPEG", "一只猫")),
        )
        // 动画 WebP：第 6 字段，眼镜端据此走 AnimatedImageDrawable 播放路径
        assertEquals(
            AiChannel.ShowImagePayload("B64WEBP", "", persist = true, animated = true),
            AiChannel.decodeShowImage(AiChannel.encodeShowImage("B64WEBP", "", persist = true, animated = true)),
        )
        // 旧端 5 字段（无 animated）按静态处理
        assertEquals(
            AiChannel.ShowImagePayload("B64", "cap", persist = true, animated = false),
            AiChannel.decodeShowImage(listOf(AiChannel.CMD_SHOW_IMAGE, "1", "B64", "cap", "1")),
        )
        assertEquals(
            "com.rokid.os.sprite.launcher" to ".page.music.MusicPageActivity",
            AiChannel.decodeOpenApp(AiChannel.encodeOpenApp("com.rokid.os.sprite.launcher", ".page.music.MusicPageActivity")),
        )
        // 未知版本一律整体丢弃
        assertNull(AiChannel.decodeOpenApp(listOf(AiChannel.CMD_OPEN_APP, "9", "p", "a")))
        assertNull(AiChannel.decodeShowImage(listOf(AiChannel.CMD_SHOW_IMAGE, "9", "x", "c")))
        // 自定义图控制指令（助手页要图 / 收起）：眼镜端两个方向都要认
        assertTrue(AiChannel.decodeCustomImgReq(AiChannel.encodeCustomImgReq()))
        assertTrue(AiChannel.decodeImageHide(AiChannel.encodeImageHide()))
        assertFalse(AiChannel.decodeCustomImgReq(listOf(AiChannel.CMD_CUSTOM_IMG_REQ, "9")))
        assertFalse(AiChannel.decodeImageHide(listOf(AiChannel.CMD_IMAGE_HIDE, "9")))
    }

    // ── 过程时间线：kind / icon 字段（尾部可选，v4.9 kind / v4.10 icon）──

    @Test
    fun `process_step 携带 kind+icon 往返`() {
        // 2026-12-17 起 encode 恒写 10 字段（尾部追加 hint/lines 空串）；位置 0–7 与 v4.10 逐字一致
        val encoded = AiChannel.encodeProcessStep("k1", "正在思考", "", "RUNNING", "THINKING", "auto_awesome")
        assertEquals(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "k1", "正在思考", "", "RUNNING", "THINKING", "auto_awesome", "", ""),
            encoded,
        )
        val f = AiChannel.decodeProcessStep(encoded)!!
        assertEquals("k1", f.key)
        assertEquals("RUNNING", f.state)
        assertEquals("THINKING", f.kind)
        assertEquals("auto_awesome", f.icon)
    }

    @Test
    fun `process_step 旧端 6 或 7 字段帧仍可解析且 kind icon 兜底空串`() {
        // 反向兼容锁：旧手机端（未升级）只发 6/7 字段，眼镜端必须照常渲染（icon 走 kind 兜底）
        val legacy6 = AiChannel.decodeProcessStep(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "k1", "正在思考", "d", "OK"),
        )!!
        assertEquals("正在思考", legacy6.label)
        assertEquals("OK", legacy6.state)
        assertEquals("", legacy6.kind)
        assertEquals("", legacy6.icon)
        val legacy7 = AiChannel.decodeProcessStep(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "k1", "正在思考", "d", "OK", "THINKING"),
        )!!
        assertEquals("THINKING", legacy7.kind)
        assertEquals("", legacy7.icon)
        // 显式空串/空白串同样归为空（不画图标，不猜兜底）
        assertEquals("", AiChannel.decodeProcessStep(AiChannel.encodeProcessStep("k", "l", "", "OK", ""))!!.kind)
        assertEquals("", AiChannel.decodeProcessStep(AiChannel.encodeProcessStep("k", "l", "", "OK", "  "))!!.kind)
        assertEquals("", AiChannel.decodeProcessStep(AiChannel.encodeProcessStep("k", "l", "", "OK", "TOOL", " "))!!.icon)
    }

    @Test
    fun `process_step 携带 hint 尾部可选字段往返且旧帧兜底空串`() {
        // 2026-12-11：ask_user 二选一的确认卡提示带选项原文（第 9 字段，尾部可选）
        val encoded = AiChannel.encodeProcessStep(
            "ask_1", "请你拍板", "问题", "AWAITING_CONFIRM", "TOOL", "", "[点头]采纳  [摇头]重写",
        )
        // 位置 0–8 与 v4.11 逐字一致（尾部追加 lines 空串，不动既有偏移）⇒ 旧端按原偏移解析照常工作
        assertEquals(listOf(AiChannel.CMD_PROCESS_STEP, "1", "ask_1", "请你拍板", "问题", "AWAITING_CONFIRM", "TOOL", "", "[点头]采纳  [摇头]重写", ""), encoded)
        val f = AiChannel.decodeProcessStep(encoded)!!
        assertEquals("[点头]采纳  [摇头]重写", f.hint)
        // v4.10 手机端（8 字段，只有 icon）：hint 兜底空串 → 确认卡回退缺省提示
        val v410 = AiChannel.decodeProcessStep(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "k1", "l", "d", "AWAITING_CONFIRM", "TOOL", "search"),
        )!!
        assertEquals("", v410.hint)
        // 显式空白串同样归为空（回退缺省提示，不把空白上屏）
        assertEquals("", AiChannel.decodeProcessStep(AiChannel.encodeProcessStep("k", "l", "", "OK", "TOOL", "", "  "))!!.hint)
    }

    @Test
    fun `process_step 携带 lines 多行清单尾部可选字段往返且旧帧兜底空串`() {
        // 2026-12-17：任务计划清单（第 10 字段，尾部可选；空串 = 沿用单行渲染）
        val lines = "done|只读调研\nnow|整理结论\ntodo|给出建议"
        val encoded = AiChannel.encodeProcessStep(
            "plan:auto", "执行计划", "2/3 · 整理结论", "RUNNING", "PLAN", "", "", lines,
        )
        // 位置 0–8 与 v4.11 逐字一致（尾部追加）⇒ 旧手机端按原偏移解析照常出单行
        assertEquals(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "plan:auto", "执行计划", "2/3 · 整理结论", "RUNNING", "PLAN", "", "", lines),
            encoded,
        )
        val f = AiChannel.decodeProcessStep(encoded)!!
        assertEquals(lines, f.lines)
        // v4.11 手机端（9 字段，只有 hint）：lines 兜底空串 → 单行渲染
        val v411 = AiChannel.decodeProcessStep(
            listOf(AiChannel.CMD_PROCESS_STEP, "1", "k1", "l", "d", "RUNNING", "PLAN", "", ""),
        )!!
        assertEquals("", v411.lines)
        // 不传 lines 时编码为尾部空串
        assertEquals("", AiChannel.decodeProcessStep(AiChannel.encodeProcessStep("k", "l", "", "OK"))!!.lines)
    }

    @Test
    fun `parsePlanLines 解析状态标题 首个竖线切分 未知状态归一 todo 空标题丢弃`() {
        // 2026-12-17 计划并入过程卡：lines = 状态|标题 × N（\n 分隔）
        val raw = "done|只读调研\nnow|整理|结论\ntodo|给出建议\n\nweird|未知状态\ntodo|\n纯标题无分隔"
        val lines = ProcessTimelineController.parsePlanLines(raw)
        assertEquals(
            listOf(
                "done" to "只读调研",
                "now" to "整理|结论",     // 只按首个 | 切，标题里的 | 保留
                "todo" to "给出建议",
                "todo" to "未知状态",     // 未知状态归一 todo（容错，不丢行）
                "todo" to "纯标题无分隔", // 无分隔符按 todo 标题处理
            ),
            lines,
        )
        // 空标题行丢弃（`todo|`）
        assertEquals(emptyList<Pair<String, String>>(), ProcessTimelineController.parsePlanLines("todo|"))
        // 空串 / 纯空白 → 空表（调用方据此走单行渲染，普通过程不受影响）
        assertTrue(ProcessTimelineController.parsePlanLines("").isEmpty())
        assertTrue(ProcessTimelineController.parsePlanLines("  \n ").isEmpty())
    }

    @Test
    fun `parsePlanLines 识别 sel 勾选态 不被归一成 todo`() {
        // 2026-12-17 四类决策：多选/分类的勾选项用 sel 状态（画 ☑），不能丢成 todo
        val lines = ProcessTimelineController.parsePlanLines("sel|城墙骑行\nnow|回民街\ntodo|大雁塔")
        assertEquals(
            listOf("sel" to "城墙骑行", "now" to "回民街", "todo" to "大雁塔"),
            lines,
        )
    }

    @Test
    fun `process_step 关键字段缺失与未知版本仍整体丢弃`() {
        assertNull(AiChannel.decodeProcessStep(listOf(AiChannel.CMD_PROCESS_STEP, "9", "k", "l", "d", "OK", "TOOL", "search")))
        assertNull(AiChannel.decodeProcessStep(listOf(AiChannel.CMD_PROCESS_STEP, "1", "", "l", "d", "OK", "TOOL")))
        assertNull(AiChannel.decodeProcessStep(listOf(AiChannel.CMD_PROCESS_STEP, "1", "k")))
        assertNull(AiChannel.decodeProcessStep(emptyList()))
    }

    @Test
    fun `步骤图标解析 覆盖全部 kind 兜底且未知返回 null`() {
        // kind 兜底表必须覆盖手机端 AgentStep.Kind 的每个枚举名（PLAN 不进帧但仍保留防御项）
        val kinds = setOf(
            "THINKING", "KNOWLEDGE", "TOOL", "COMPRESS",
            "PLAN", "SUMMARY", "FRAMEWORK", "MEMORY", "REFLECT",
        )
        val mapped = kinds.mapNotNull { ProcessTimelineController.stepIconId(null, it) }
        // 每个已知 kind 都必须能推出图标（少一个 = 某类步骤静默丢图标）
        assertEquals(kinds.size, mapped.size)
        // 推出的图标互不相同（否则两类步骤画同一个图标，等于没区分）
        assertEquals(mapped.size, mapped.toSet().size)
        // 手机端 iconId 契约集合（= phone-app StepIconMap.ALL_IDS，改任一端必须同步另一端）
        val contract = setOf(
            "auto_awesome", "menu_book", "build", "compress", "checklist",
            "check_circle", "settings", "storage", "report",
            "search", "web", "folder_open", "terminal", "music_note",
            "alarm", "visibility", "smartphone", "image", "photo_camera",
            "mic", "science", "smart_toy", "track_changes", "info",
            "cast", "extension",
        )
        // 契约内每个 iconId 都必须解析成功（漏一个 = 手机端新图标在眼镜端静默消失）
        assertEquals(contract.size, contract.mapNotNull { ProcessTimelineController.stepIconId(it, null) }.size)
        // 优先用下发的 iconId；iconId 缺失/非法时按 kind 兜底
        assertEquals("search", ProcessTimelineController.stepIconId("search", "TOOL"))
        assertEquals("auto_awesome", ProcessTimelineController.stepIconId(null, "THINKING"))
        assertEquals("auto_awesome", ProcessTimelineController.stepIconId("not_in_table", "THINKING"))
        // 未知/空不画图标，且不猜兜底
        assertNull(ProcessTimelineController.stepIconId(null, null))
        assertNull(ProcessTimelineController.stepIconId("", ""))
        assertNull(ProcessTimelineController.stepIconId("   ", "   "))
        assertNull(ProcessTimelineController.stepIconId("not_in_table", "NOT_A_KIND"))
        // 锚定具体映射：改兜底表必须同步改这里（否则换图标无声漂移）
        assertEquals("auto_awesome", ProcessTimelineController.stepIconId(null, "THINKING")) // 星芒（原 psychology）
        assertEquals("build", ProcessTimelineController.stepIconId(null, "TOOL"))            // 扳手兜底
        assertEquals("check_circle", ProcessTimelineController.stepIconId(null, "SUMMARY"))  // 对勾圆（原 flag）
    }

    @Test
    fun `imu_ctrl 第3字段 keepAlive 编解码与旧版兼容`() {
        // 新手机端：显式带第 3 字段
        assertEquals(
            listOf(AiChannel.CMD_IMU_START, "1", "1"),
            AiChannel.encodeImuControl(true, screenOffKeepAlive = true),
        )
        assertEquals(
            listOf(AiChannel.CMD_IMU_START, "1", "0"),
            AiChannel.encodeImuControl(true, screenOffKeepAlive = false),
        )
        // 默认不带保活（交互按需拉流）
        assertEquals(
            listOf(AiChannel.CMD_IMU_STOP, "1", "0"),
            AiChannel.encodeImuControl(false),
        )
        // 解码：keepAlive 只认第 3 字段
        assertTrue(AiChannel.decodeImuControlKeepAlive(listOf(AiChannel.CMD_IMU_START, "1", "1")))
        assertFalse(AiChannel.decodeImuControlKeepAlive(listOf(AiChannel.CMD_IMU_START, "1", "0")))
        // 旧手机端只发 2 字段 → 按 false 处理（行为与历史版本一致）
        assertFalse(AiChannel.decodeImuControlKeepAlive(listOf(AiChannel.CMD_IMU_START, "1")))
        assertFalse(AiChannel.decodeImuControlKeepAlive(emptyList()))
        // start/stop 解析不受第 3 字段影响
        assertEquals(true, AiChannel.decodeImuControl(listOf(AiChannel.CMD_IMU_START, "1", "1")))
        assertEquals(false, AiChannel.decodeImuControl(listOf(AiChannel.CMD_IMU_STOP, "1", "1")))
    }
}
