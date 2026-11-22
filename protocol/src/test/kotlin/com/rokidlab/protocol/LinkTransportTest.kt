package com.rokidlab.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 传输层常量的结构性护栏：双端共享 `:protocol/LinkTransport`，任何一端把 LabLink
 * 又改回共用 SPP UUID，都会让 2026-11-06 的「常驻长连接被短连接踢掉」故障复发。
 */
class LinkTransportTest {

    @Test
    fun `lablink uses a dedicated SCN distinct from shared SPP`() {
        assertNotEquals(
            "LabLink 必须走独立 SCN；与 5556/7660/8849 共用 SPP 时，" +
                "旧通道每次新建 RFCOMM 都会把 LabLink 的常驻连接 CLOSE 掉",
            LinkTransport.TUNNEL_UUID,
            LinkTransport.LABLINK_UUID,
        )
    }

    @Test
    fun `lablink ports stay consistent with existing local-port allocation rule`() {
        assertEquals(7700, LinkTransport.LABLINK_PORT)
        // ConnectionRouteManager: localPort = BT_LOCAL_PORT_BASE(5556) + targetPort - 5555
        assertEquals(5556 + LinkTransport.LABLINK_PORT - 5555, LinkTransport.LABLINK_LOCAL_PORT)
    }
}
