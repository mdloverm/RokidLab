package com.rokidlab.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** AUTH 握手（docs §5.2）：定长记录编解码 + 超时/拒绝语义 */
class AuthTest {

    private fun req() = Auth.Request(
        version = 3,
        caps = 0x1F,
        sessionId = ByteArray(16) { it.toByte() },
        token = "0123456789ABCDEF".toByteArray(),
        role = Auth.ROLE_CLIENT,
    )

    @Test
    fun `request record is 44 bytes and roundtrips`() {
        val bytes = Auth.encodeRequest(req())
        assertEquals(Auth.RECORD_SIZE, bytes.size)
        val parsed = Auth.parseRequest(bytes)!!
        assertEquals(3, parsed.version)
        assertEquals(0x1F, parsed.caps)
        assertArrayEquals(req().sessionId, parsed.sessionId)
        assertArrayEquals(req().token, parsed.token)
        assertEquals(Auth.ROLE_CLIENT, parsed.role)
    }

    @Test
    fun `response record roundtrips`() {
        val bytes = Auth.encodeResponse(Auth.Response(true, 3, 0x07))
        assertEquals(Auth.RECORD_SIZE, bytes.size)
        val parsed = Auth.parseResponse(bytes)!!
        assertTrue(parsed.accepted)
        assertEquals(3, parsed.negotiatedVersion)
        assertEquals(0x07, parsed.caps)
    }

    @Test
    fun `magic mismatch returns null - never throws`() {
        val bytes = Auth.encodeRequest(req())
        bytes[0] = 'X'.code.toByte()
        assertNull(Auth.parseRequest(bytes))
        assertNull(Auth.parseResponse(bytes))
    }

    @Test
    fun `bad role rejected`() {
        val bytes = Auth.encodeRequest(req())
        bytes[41] = 0x7F
        assertNull(Auth.parseRequest(bytes))
    }

    @Test
    fun `exchange roundtrip over piped streams`() {
        val clientIn = java.io.PipedInputStream()
        val serverOut = DataOutputStream(java.io.PipedOutputStream(clientIn))
        val serverIn = java.io.PipedInputStream()
        val clientOut = DataOutputStream(java.io.PipedOutputStream(serverIn))
        val done = CountDownLatch(1)
        val error = java.util.concurrent.atomic.AtomicReference<Exception?>()
        Thread {
            try {
                val got = Auth.readRequest(DataInputStream(serverIn))
                assertEquals(3, got.version)
                Auth.writeResponse(serverOut, Auth.Response(true, 3, got.caps))
            } catch (e: Exception) {
                error.set(e)
            } finally {
                done.countDown()
            }
        }.start()
        val res = Auth.exchange(DataInputStream(clientIn), clientOut, req())
        assertTrue(res.accepted)
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertNull(error.get())
    }

    @Test
    fun `exchange times out when peer silent`() {
        val input = DataInputStream(java.io.ByteArrayInputStream(ByteArray(0)))
        val output = DataOutputStream(java.io.ByteArrayOutputStream())
        val t0 = System.currentTimeMillis()
        try {
            Auth.exchange(input, output, req(), timeoutMs = 200)
            assertFalse("must throw", true)
        } catch (e: AuthException) {
            assertTrue(e.message!!.contains("timeout") || e.message!!.contains("io error"))
            assertTrue(System.currentTimeMillis() - t0 < 1_500)
        }
    }

    @Test
    fun `exchange rejects magic mismatch as bad record`() {
        val bad = ByteArray(Auth.RECORD_SIZE)
        bad[0] = 'X'.code.toByte()
        val input = DataInputStream(java.io.ByteArrayInputStream(bad))
        val output = DataOutputStream(java.io.ByteArrayOutputStream())
        try {
            Auth.exchange(input, output, req(), timeoutMs = 1_000)
            assertFalse("must throw", true)
        } catch (e: AuthException) {
            assertTrue(e.message!!.contains("bad record"))
        }
    }
}
