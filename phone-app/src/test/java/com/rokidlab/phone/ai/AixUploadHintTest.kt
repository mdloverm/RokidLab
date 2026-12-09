package com.rokidlab.phone.ai

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AIUI .aix 上传失败提示分流（2026-12-07「更新重装」双线路失败驱动）。
 *
 * 真机日志有两种失败形态，必须给用户不同提示：
 *  - 8848 WebServer 未就绪：两条线路都 `unexpected end of stream` / `EOFException size=0`；
 *    提示用户去眼镜确认 AssistServer 已启动。
 *  - 线路本身不通：allHttpEndpoints 返回空（no route）；提示用户确认配对连接。
 * 另一类「线路通、服务也活，但上传返回业务错误」走通用失败提示，不能误归到前两类。
 */
class AixUploadHintTest {

    @Test
    fun `webserver 未就绪且 EOF 归到服务未就绪`() {
        val err = "127.0.0.1:8849 java.io.IOException: unexpected end of stream; " +
            "Caused by: java.io.EOFException: \\n not found: size=0"
        val hint = AiuiProject.aixUploadHint(webServerReady = false, errText = err)
        assertTrue(hint.contains("8848"))
        assertTrue(hint.contains("未就绪"))
        assertTrue(hint.contains("AssistServer"))
    }

    @Test
    fun `ECONNREFUSED 也算服务未就绪`() {
        val hint = AiuiProject.aixUploadHint(
            webServerReady = false,
            errText = "127.0.0.1:8849 ConnectException: Connection refused",
        )
        assertTrue(hint.contains("未就绪"))
    }

    @Test
    fun `无线路归到连不上眼镜`() {
        val hint = AiuiProject.aixUploadHint(
            webServerReady = false,
            errText = "no route（WiFi 与蓝牙隧道均不可用）",
        )
        assertTrue(hint.contains("连不上眼镜"))
        assertTrue(hint.contains("配对"))
    }

    @Test
    fun `探活失败但错误是 timeout 归到连不上眼镜`() {
        val hint = AiuiProject.aixUploadHint(
            webServerReady = false,
            errText = "127.0.0.1:8849 SocketTimeoutException: timeout",
        )
        assertTrue(hint.contains("连不上眼镜"))
    }

    @Test
    fun `服务已就绪的一般失败走通用提示`() {
        val hint = AiuiProject.aixUploadHint(
            webServerReady = true,
            errText = "眼镜上传服务返回异常：{\"isSuccess\":false}",
        )
        assertTrue(hint.startsWith("上传到眼镜失败"))
        assertTrue(!hint.contains("连不上眼镜"))
        assertTrue(!hint.contains("未就绪"))
    }

    @Test
    fun `大小写不敏感的大小写混合 EOF`() {
        val hint = AiuiProject.aixUploadHint(
            webServerReady = false,
            errText = "EOFEXCEPTION: Size=0",
        )
        assertTrue(hint.contains("未就绪"))
    }
}
