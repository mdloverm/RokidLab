package com.rokidlab.phone.glasses

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 镜腿折叠 → 连接状态/业务可达性判定的纯 JVM 测试。
 *
 * 背景：CXR SDK 的链路回调在眼镜休眠时不会触发，`cxrlConnected`/`glassBtConnected`
 * 会一直为真。佩戴状态是一等信号，必须能单独把「已连接」翻成 false。
 */
class CxrConnectionStateTest {

    @Test
    fun `链路与蓝牙都连着且默认佩戴时视为已连接`() {
        val s = CxrConnectionState(authorized = true, cxrlConnected = true, glassBtConnected = true)
        assertTrue(s.connected)
        assertFalse(s.connecting)
    }

    @Test
    fun `镜腿折叠时即使链路仍连也判未连接`() {
        val s = CxrConnectionState(
            authorized = true,
            cxrlConnected = true,
            glassBtConnected = true,
            wearing = false,
        )
        assertFalse("折叠不能再显示已连接", s.connected)
        assertFalse("折叠也不能显示连接中", s.connecting)
    }

    @Test
    fun `折叠后展开恢复为已连接`() {
        val folded = CxrConnectionState(cxrlConnected = true, glassBtConnected = true, wearing = false)
        assertFalse(folded.connected)
        assertTrue(folded.copy(wearing = true).connected)
    }

    @Test
    fun `旧设备不报佩戴状态时默认不误判为断开`() {
        val s = CxrConnectionState(cxrlConnected = true, glassBtConnected = true)
        assertTrue("wearing 默认必须为 true，否则旧设备被误杀", s.connected)
    }

    @Test
    fun `只连了一路且折叠时不显示连接中`() {
        val s = CxrConnectionState(authorized = true, cxrlConnected = true, glassBtConnected = false, wearing = false)
        assertFalse(s.connecting)
    }
}
