package com.rokidlab.phone.store

import com.rokidlab.phone.R
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.ai.AgentTaskStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-11-22 dsh 对齐三件套的纯逻辑测试：桌宠姿态状态机 / 历史轮次抽取 / 定时任务描述。
 * 全部是无状态纯函数（项目一贯的接缝提取做法），不碰 Context/IO。
 */
class ChatSidePanelDshParityTest {

    // ═══ PetStateMachine：dsh 姿态解析优先级 ═══

    @Test
    fun `拖拽方向优先于一切且按 dx 符号选 running-left 或 right`() {
        assertEquals(
            "running-left",
            PetStateMachine.resolve(transient = "waving", dragging = true, dragDir = -1, busy = true),
        )
        assertEquals(
            "running-right",
            PetStateMachine.resolve(transient = "jumping", dragging = true, dragDir = 1, busy = true),
        )
    }

    @Test
    fun `瞬态优先于忙碌与等待用户`() {
        assertEquals(
            "jumping",
            PetStateMachine.resolve(transient = "jumping", dragging = false, dragDir = 1, busy = true, waitingForUser = true),
        )
    }

    @Test
    fun `未登记的瞬态名被忽略回落基态（防脏字符串卡死姿态）`() {
        assertEquals(
            "running",
            PetStateMachine.resolve(transient = "bogus", dragging = false, dragDir = 1, busy = true),
        )
        assertEquals(
            "idle",
            PetStateMachine.resolve(transient = "bogus", dragging = false, dragDir = 1, busy = false),
        )
    }

    @Test
    fun `等待用户优先于忙碌跑动`() {
        assertEquals(
            "waiting",
            PetStateMachine.resolve(transient = null, dragging = false, dragDir = 1, busy = true, waitingForUser = true),
        )
    }

    @Test
    fun `忙碌跑动与待机兜底`() {
        assertEquals("running", PetStateMachine.resolve(null, false, 1, busy = true))
        assertEquals("idle", PetStateMachine.resolve(null, false, 1, busy = false))
    }

    @Test
    fun `瞬态时长一轮帧和且 failed 与 review 加倍`() {
        // waving 4 帧：140×3 + 280 = 700
        assertEquals(700L, PetStateMachine.transientDurationMs("waving"))
        // jumping 5 帧：140×4 + 280 = 840
        assertEquals(840L, PetStateMachine.transientDurationMs("jumping"))
        // failed 8 帧：140×7 + 240 = 1220，结果姿态停留 ×2
        assertEquals(2440L, PetStateMachine.transientDurationMs("failed"))
        // review 6 帧：150×5 + 280 = 1030，×2
        assertEquals(2060L, PetStateMachine.transientDurationMs("review"))
        // 未知名时长 0（resolve 据此忽略）
        assertEquals(0L, PetStateMachine.transientDurationMs("bogus"))
    }

    // ═══ ChatTurns：历史轮次抽取 ═══

    private fun msg(id: Long, isUser: Boolean, content: String, isStatus: Boolean = false) =
        ChatMsg(id = id, isUser = isUser, content = content, time = "10:0$id", isStatus = isStatus)

    @Test
    fun `只取用户非状态消息且最近在上`() {
        val msgs = listOf(
            msg(1, isUser = true, content = "第一问"),
            msg(2, isUser = false, content = "AI 回答"),
            msg(3, isUser = true, content = "第二问"),
            msg(4, isUser = true, content = "状态条", isStatus = true),
        )
        val turns = ChatTurns.userTurns(msgs)
        // index 是消息列表下标（= LazyColumn item 下标），不是消息 id：m3 下标 2、m1 下标 0
        assertEquals(listOf(2, 0), turns.map { it.index })
        assertEquals(listOf("第二问", "第一问"), turns.map { it.preview })
    }

    @Test
    fun `preview 压缩空白且截 60 字`() {
        val long = "a".repeat(80) + "\n  " + "b".repeat(10)
        val turns = ChatTurns.userTurns(listOf(msg(1, isUser = true, content = long)))
        val preview = turns.single().preview
        assertEquals(60, preview.length)
        assertTrue("不得含换行", preview.none { it == '\n' })
    }

    @Test
    fun `空内容回落省略号且上限 max 生效`() {
        val many = (1..30).map { msg(it.toLong(), isUser = true, content = "问题$it") }
        assertEquals(20, ChatTurns.userTurns(many).size)
        val empty = ChatTurns.userTurns(listOf(msg(1, isUser = true, content = "   ")))
        assertEquals("…", empty.single().preview)
    }

    // ═══ SidePanelTaskLogic：调度描述 / 状态徽标 / 下次触发 ═══

    @Test
    fun `调度描述映射到正确的资源与参数`() {
        val (id1, args1) = SidePanelTaskLogic.describeSchedule(TimerSchedule.Interval(seconds = 30L, count = 5))
        assertEquals(R.string.side_task_desc_interval, id1)
        assertEquals(2, args1.size)

        val (id2, args2) = SidePanelTaskLogic.describeSchedule(TimerSchedule.FixedTime(hour = 8, minute = 5, repeatDaily = true))
        assertEquals(R.string.side_task_desc_fixed_daily, id2)
        assertEquals("08:05", args2[0])

        val (id3, _) = SidePanelTaskLogic.describeSchedule(TimerSchedule.FixedTime(hour = 22, minute = 0, repeatDaily = false))
        assertEquals(R.string.side_task_desc_fixed_once, id3)

        val (id4, args4) = SidePanelTaskLogic.describeSchedule(TimerSchedule.Countdown(seconds = 120L))
        assertEquals(R.string.side_task_desc_countdown, id4)
        assertEquals(120L, args4[0])
    }

    @Test
    fun `状态徽标映射`() {
        assertEquals(R.string.side_task_status_running, SidePanelTaskLogic.statusRes(AgentTaskStore.STATUS_RUNNING))
        assertEquals(R.string.side_task_status_interrupted, SidePanelTaskLogic.statusRes(AgentTaskStore.STATUS_INTERRUPTED))
        assertEquals(R.string.side_task_status_budget, SidePanelTaskLogic.statusRes(AgentTaskStore.STATUS_BUDGET_EXHAUSTED))
    }

    @Test
    fun `下次触发分钟换算（未排程 null 已到点 0 未来向上取整）`() {
        val now = 1_000_000L
        assertEquals(null, SidePanelTaskLogic.nextInMinutes(nextAt = 0, now = now))
        assertEquals(0L, SidePanelTaskLogic.nextInMinutes(nextAt = now, now = now))
        assertEquals(1L, SidePanelTaskLogic.nextInMinutes(nextAt = now + 30_000, now = now))
        assertEquals(2L, SidePanelTaskLogic.nextInMinutes(nextAt = now + 61_000, now = now))
    }

    // ═══ DshPetSettings / PetSleepLogic：插件设置消费端 ═══

    @Test
    fun `宠物设置解析 全字段生效且缩放钳制在 0点5 到 4`() {
        val v = DshPetSettings.parse(
            """{"enabled":false,"petScale":9,"hideWhenIdle":true,"startSleeping":true}""",
        )
        assertEquals(false, v.enabled)
        assertEquals(4f, v.petScale, 0.001f)
        assertEquals(true, v.hideWhenIdle)
        assertEquals(true, v.startSleeping)
    }

    @Test
    fun `宠物设置解析 坏输入回落全默认`() {
        for (bad in listOf(null, "", "null", "not-json", "{broken")) {
            val v = DshPetSettings.parse(bad)
            assertEquals(true, v.enabled)
            assertEquals(1f, v.petScale, 0.001f)
            assertEquals(false, v.hideWhenIdle)
            assertEquals(false, v.startSleeping)
        }
    }

    @Test
    fun `入睡判定 默认 60 秒静默阈值`() {
        assertTrue(PetSleepLogic.shouldSleep(lastActivityAt = 0, now = 60_000))
        assertFalse(PetSleepLogic.shouldSleep(lastActivityAt = 0, now = 59_999))
        // 自定义阈值（dsh sleepAfterMs 可配）
        assertTrue(PetSleepLogic.shouldSleep(lastActivityAt = 100, now = 350, sleepAfterMs = 250))
    }

    // ═══ SidePanelTabs：侧栏页签（2026-11-22 Tab 改版，取代 SidePanelOrder 排序记忆）═══

    @Test
    fun `页签顺序固定为五项且默认首页是历史`() {
        // 2026-11-24 美化改版：pet → theme（美化，内含壁纸/桌宠分项）；plugins 保留放功能类
        assertEquals(
            listOf("history", "tasks", "theme", "skills", "plugins"),
            SidePanelTabs.ALL,
        )
        assertEquals("history", SidePanelTabs.DEFAULT)
    }

    @Test
    fun `页签文案资源映射到各区块标题`() {
        assertEquals(R.string.chat_side_panel_section_history, SidePanelTabs.labelRes("history"))
        assertEquals(R.string.chat_side_panel_section_tasks, SidePanelTabs.labelRes("tasks"))
        assertEquals(R.string.chat_side_panel_section_theme, SidePanelTabs.labelRes("theme"))
        assertEquals(R.string.chat_side_panel_section_skills, SidePanelTabs.labelRes("skills"))
        assertEquals(R.string.chat_side_panel_section_plugins, SidePanelTabs.labelRes("plugins"))
    }

    @Test
    fun `选中页签可见则保持 消失则吸附回第一个可见页签 全空为 null`() {
        val visible = listOf("history", "skills")
        assertEquals("skills", SidePanelTabs.snap("skills", visible))
        assertEquals("history", SidePanelTabs.snap("tasks", visible)) // 任务清除后选中失效 → 吸附
        assertEquals(null, SidePanelTabs.snap("tasks", emptyList()))
        assertEquals("history", SidePanelTabs.snap(null, visible))
    }

    // ── seat 侧栏回落取数：覆盖层修复不得再把 seat 打死 ─────────

    @Test
    fun `seat 回落读 sidePanelClientPath 而不是覆盖层专用 clientPath`() {
        val src = File(findSourceSet(), "java/com/rokidlab/phone/store/DshSeatHost.kt").readText(Charsets.UTF_8)
        val start = src.indexOf("private fun activeClientPath")
        assertTrue("找不到 activeClientPath", start >= 0)
        val end = src.indexOf("\n    }", start)
        assertTrue("找不到 activeClientPath 函数体结束", end > start)
        val body = src.substring(start, end)
        assertTrue("seat 必须回落 sidePanelClientPath，实际=$body", body.contains("sidePanelClientPath"))
        assertFalse("覆盖层专用 clientPath 已固定 null，不得再作 seat 回落源", body.contains("DshPetOverlayState.clientPath"))
    }

    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/store/ChatGroupStore.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
