package com.rokidlab.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * AUTH 握手（docs §5.2）：认证先于复用层（TLS 先于 HTTP/2 的分层共识）。
 *
 * 固定 44 字节定长记录，双方向同一长度：
 *   请求: magic(4) "LL3A" | version(1) | caps(4) | sessionId(16) | token(16) | role(1) | reserved(2)
 *   应答: magic(4) "LL3A" | accepted(1) | negotiatedVersion(1) | caps(4) | reserved(34)
 *
 * token 引导：手机生成 16B 随机 token 经 CXR ll_discover 下发（官方配对链路天然鉴权）；
 * 眼镜端监听只接受携带该 token 的 AUTH。RFCOMM 路径由配对链路鉴权，token 仍校验（纵深防御）。
 */
object Auth {
    const val RECORD_SIZE = 44
    const val ROLE_CLIENT = 1.toByte()
    const val ROLE_SERVER = 2.toByte()

    class Request(
        val version: Int,
        val caps: Int,
        val sessionId: ByteArray,
        val token: ByteArray,
        val role: Byte,
    ) {
        init {
            require(sessionId.size == 16) { "sessionId must be 16 bytes" }
            require(token.size == 16) { "token must be 16 bytes" }
        }
    }

    class Response(
        val accepted: Boolean,
        val negotiatedVersion: Int,
        val caps: Int,
    )

    fun encodeRequest(req: Request): ByteArray {
        val buf = ByteArray(RECORD_SIZE)
        System.arraycopy(LinkTiming.AUTH_MAGIC.toByteArray(Charsets.US_ASCII), 0, buf, 0, 4)
        buf[4] = req.version.toByte()
        FrameCodec.writeU32(buf, 5, req.caps)
        System.arraycopy(req.sessionId, 0, buf, 9, 16)
        System.arraycopy(req.token, 0, buf, 25, 16)
        buf[41] = req.role
        return buf
    }

    fun encodeResponse(res: Response): ByteArray {
        val buf = ByteArray(RECORD_SIZE)
        System.arraycopy(LinkTiming.AUTH_MAGIC.toByteArray(Charsets.US_ASCII), 0, buf, 0, 4)
        buf[4] = if (res.accepted) 1 else 0
        buf[5] = res.negotiatedVersion.toByte()
        FrameCodec.writeU32(buf, 6, res.caps)
        return buf
    }

    /** 解析记录；magic 不符返回 null（触发拒连/重同步） */
    fun parseRequest(buf: ByteArray): Request? {
        if (buf.size < RECORD_SIZE || !magicMatches(buf)) return null
        val version = buf[4].toInt() and 0xFF
        val caps = FrameCodec.readU32(buf, 5)
        val sessionId = buf.copyOfRange(9, 25)
        val token = buf.copyOfRange(25, 41)
        val role = buf[41]
        if (role != ROLE_CLIENT && role != ROLE_SERVER) return null
        return Request(version, caps, sessionId, token, role)
    }

    fun parseResponse(buf: ByteArray): Response? {
        if (buf.size < RECORD_SIZE || !magicMatches(buf)) return null
        val accepted = (buf[4].toInt() and 0xFF) == 1
        val version = buf[5].toInt() and 0xFF
        val caps = FrameCodec.readU32(buf, 6)
        return Response(accepted, version, caps)
    }

    private fun magicMatches(buf: ByteArray): Boolean {
        val magic = LinkTiming.AUTH_MAGIC.toByteArray(Charsets.US_ASCII)
        for (i in magic.indices) {
            if (buf[i] != magic[i]) return false
        }
        return true
    }

    /**
     * 客户端发起 AUTH，带超时（独立线程 + join 兜底 —— BluetoothSocket 无超时 API，
     * 沿用 BtTunnelServer 握手的既有模式）。超时/IO 异常抛 [AuthException]。
     */
    fun exchange(
        input: DataInputStream,
        output: DataOutputStream,
        request: Request,
        timeoutMs: Long = LinkTiming.AUTH_TIMEOUT_MS,
    ): Response {
        val result = AtomicReference<Response?>()
        val error = AtomicReference<Exception?>()
        val t = Thread {
            try {
                synchronized(output) { output.write(encodeRequest(request)); output.flush() }
                val buf = ByteArray(RECORD_SIZE)
                input.readFully(buf)
                result.set(parseResponse(buf))
            } catch (e: Exception) {
                error.set(e)
            }
        }
        t.isDaemon = true
        t.start()
        t.join(timeoutMs)
        if (t.isAlive) throw AuthException("AUTH timeout after ${timeoutMs}ms")
        error.get()?.let { throw AuthException("AUTH io error: ${it.message}", it) }
        return result.get() ?: throw AuthException("AUTH bad record (magic mismatch)")
    }

    /**
     * 服务端读取 AUTH 请求。超时/IO 异常/非法记录抛 [AuthException]，
     * 由调用方拒绝连接（连续失败 3 次 → 拉黑 60s 的策略在宿主层实现）。
     */
    fun readRequest(input: DataInputStream, timeoutMs: Long = LinkTiming.AUTH_TIMEOUT_MS): Request {
        val result = AtomicReference<Request?>()
        val error = AtomicReference<Exception?>()
        val t = Thread {
            try {
                val buf = ByteArray(RECORD_SIZE)
                input.readFully(buf)
                result.set(parseRequest(buf))
            } catch (e: Exception) {
                error.set(e)
            }
        }
        t.isDaemon = true
        t.start()
        t.join(timeoutMs)
        if (t.isAlive) throw AuthException("AUTH read timeout after ${timeoutMs}ms")
        error.get()?.let {
            if (it is EOFException) throw AuthException("peer closed during AUTH", it)
            throw AuthException("AUTH io error: ${it.message}", it)
        }
        return result.get() ?: throw AuthException("AUTH bad record (magic mismatch)")
    }

    fun writeResponse(output: DataOutputStream, response: Response) {
        synchronized(output) { output.write(encodeResponse(response)); output.flush() }
    }
}

class AuthException(message: String, cause: Exception? = null) : IOException(message, cause)
