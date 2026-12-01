package com.rokidlab.phone.ai.session.web

import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionRecord
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 会话事件流的 **SSE 跟随器**（4c-2，纯 JVM 可单测）。
 *
 * 对齐 DSH follow 事件流的消费方式：客户端带着 `afterSeq` 游标连上来，先把游标之后的
 * 历史回填，再实时推送新落盘的事件；空闲时发 SSE 注释行心跳保活（EventSource 忽略
 * `:` 开头的行）。wire 格式与落盘同源（[SessionLog.encode]），页面端用同一套渲染
 * 逻辑吃分页与跟随两种来源，不会分叉。
 *
 * ## 顺序与不重不漏
 *  - **先订阅后回填**：订阅先于回填注册，回填期间落盘的事件会先入队而不是丢掉；
 *    drain 队列时以 `seq > lastSeq` 过滤，天然吃掉"订阅-回填"竞态窗口里的重复 ——
 *    同一事件最多在队列里多躺一份，不会丢也不会重发。
 *  - **会话过滤在观察者侧**：append 的派发发生在写锁内（见 SessionLog 的观察者契约），
 *    观察者必须零阻塞 —— 这里只做一次 sessionId 比较和队列入队
 *    （[ConcurrentLinkedQueue]，无锁），任何更重的工作都挪到 drain 循环里。
 *  - **退出条件**：[stopped] 为真（服务器关闭/连接断开）或 [write] 抛异常（对端断开
 *    是最常见路径）即止；退出时**必定退订**（finally），不往全局观察者列表漏挂 lambda。
 */
internal class SessionFollowStream(
    /** 回填数据源：游标之后的历史记录（实现方按会话 id 读，失败返回空） */
    private val backfill: () -> List<SessionRecord>,
    /** 注册观察者，返回退订函数。观察者收到 (日志实例, 记录)，日志实例用于识别会话 */
    private val subscribe: (((SessionLog, SessionRecord) -> Unit)) -> (() -> Unit),
    /** 空闲心跳间隔（毫秒）；SSE 注释行，EventSource 当 keep-alive */
    private val heartbeatMs: Long = 15_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * 运行跟随流直到停止。**阻塞调用**——socket 层放在连接线程里跑。
     * `write` 收到的就是一行现成的 SSE 帧（`data: {...}\n\n` 或 `: ping\n\n`），
     * 直接写出即可；抛异常视为客户端断开，正常返回。
     */
    fun run(sessionId: String, afterSeq: Long, write: (String) -> Unit, stopped: () -> Boolean) {
        val queue = ConcurrentLinkedQueue<SessionRecord>()
        val unsubscribe = subscribe { log, record ->
            if (log.sessionId() == sessionId) queue.add(record)
        }
        try {
            var lastSeq = afterSeq
            // 回填：seq 升序、>游标。与队列入队的竞态由下面的 seq 过滤兜底
            backfill().filter { it.seq > afterSeq }.sortedBy { it.seq }.forEach { r ->
                write("data: " + SessionLog.encode(r) + "\n\n")
                if (r.seq > lastSeq) lastSeq = r.seq
            }
            var lastEmit = clock()
            while (!stopped()) {
                val r = queue.poll()
                if (r != null) {
                    if (r.seq > lastSeq) {
                        write("data: " + SessionLog.encode(r) + "\n\n")
                        lastSeq = r.seq
                    }
                    lastEmit = clock()
                    continue
                }
                if (clock() - lastEmit >= heartbeatMs) {
                    write(": ping\n\n")
                    lastEmit = clock()
                }
                Thread.sleep(POLL_MS)
            }
        } catch (_: Exception) {
            // 客户端断开（write 抛 IOException）是最常见的正常退出路径
        } finally {
            unsubscribe()
        }
    }

    private companion object {
        /** 空转轮询间隔：对调试场景足够顺滑，CPU 占用可忽略 */
        const val POLL_MS = 20L
    }
}
