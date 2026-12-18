package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 会话级计划模式位（[ChatSessionMeta.planMode]，v12）在索引序列化 / 重建里的契约。
 *
 * 锁住：
 *  1. true 往返不丢（重启后会话仍记得处于计划模式）；
 *  2. false 不落字段、老索引缺字段按 false（向后兼容：老版本读到不报错，缺省即普通模式）；
 *  3. 索引损坏重建（[ChatSessionStore.rebuildIndexFrom]）时回到 false —— 模式位只存在索引里，
 *     重建不假装记得（与 systemPrompt / groupId 同一条纪律）。
 */
class ChatSessionPlanModeTest {

    private fun meta(planMode: Boolean, planModeSince: Long = 0L) = ChatSessionMeta(
        id = "s1",
        title = "计划模式会话",
        createdAt = 1L,
        updatedAt = 2L,
        preview = "我：帮我规划一下",
        messageCount = 2,
        planMode = planMode,
        planModeSince = planModeSince,
    )

    @Test
    fun `planMode 为 true 时往返不丢`() {
        val json = ChatSessionStore.toIndexJson(listOf(meta(planMode = true)))
        val back = ChatSessionStore.parseIndexOrNull(json)
        assertNotNull(back)
        assertTrue(back!!.single().planMode)
    }

    @Test
    fun `planModeSince 随 true 往返不丢且 false 时不落字段`() {
        // 进入时刻打点（2026-12-17）：横幅靠它区分「本模式内新出的计划」与上一任务的残留卡
        val json = ChatSessionStore.toIndexJson(listOf(meta(planMode = true, planModeSince = 1234567890L)))
        val back = ChatSessionStore.parseIndexOrNull(json)
        assertNotNull(back)
        assertEquals("planModeSince 应随索引往返", 1234567890L, back!!.single().planModeSince)
        // false（退出）时不落字段：退出后两个位都该消失
        val offJson = ChatSessionStore.toIndexJson(listOf(meta(planMode = false)))
        assertFalse("退出后不该再落 planModeSince", offJson.contains("planModeSince"))
        assertEquals("缺字段 = 0", 0L, ChatSessionStore.parseIndexOrNull(offJson)!!.single().planModeSince)
        // 老索引（v12 初版只有 planMode）缺 planModeSince 按 0 处理
        val legacy = """[{"id":"s1","title":"旧","createdAt":1,"updatedAt":2,"preview":"","messageCount":0,"planMode":true}]"""
        assertEquals(0L, ChatSessionStore.parseIndexOrNull(legacy)!!.single().planModeSince)
    }

    @Test
    fun `planMode 为 false 时不落字段且解析回 false`() {
        val json = ChatSessionStore.toIndexJson(listOf(meta(planMode = false)))
        assertFalse("false 不该写进索引（留白）", json.contains("planMode"))
        val back = ChatSessionStore.parseIndexOrNull(json)
        assertFalse(back!!.single().planMode)
    }

    @Test
    fun `老索引缺 planMode 字段按 false 处理`() {
        val old = """[{"id":"s1","title":"旧会话","createdAt":1,"updatedAt":2,"preview":"","messageCount":0}]"""
        val back = ChatSessionStore.parseIndexOrNull(old)
        assertNotNull(back)
        assertFalse("缺字段 = 普通模式", back!!.single().planMode)
    }

    @Test
    fun `索引重建后计划模式位回到 false`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "planmode-test-${System.nanoTime()}")
        dir.mkdirs()
        try {
            File(dir, "s1" + ChatSessionStore.SESSION_FILE_SUFFIX).writeText("{}\n")
            val rebuilt = ChatSessionStore.rebuildIndexFrom(
                sessionDir = dir,
                readCount = { 1 },
                titleOf = { "重建标题" },
                previewOf = { "重建预览" },
            )
            assertTrue("应重建出一条会话", rebuilt.size == 1)
            assertFalse("重建不恢复模式位", rebuilt.single().planMode)
        } finally {
            dir.deleteRecursively()
        }
    }
}
