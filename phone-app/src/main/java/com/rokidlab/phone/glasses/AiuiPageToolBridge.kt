package com.rokidlab.phone.glasses

import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 页面工具桥（ink 0.20 配套）：手机端 agent → 眼镜 AIUI 页面注册工具的请求-应答等待表。
 *
 * 链路（双端同源协议，勿单侧改动）：
 *  1. 手机端 [AiuiFrontendController.callPageTool] / [AiuiFrontendController.listPageToolsFromGlasses]
 *     生成 cbId，经 AIUI_HOST_TOPIC 下发 `pagetool`/`pagetools`，并调 [await] 阻塞等待；
 *  2. 眼镜端 AiuiHostController 收到 → AiuiLinkActivity.dispatchPageToolToActive /
 *     dispatchPageToolsListToActive → host.js 经 view.modelContext 执行/枚举；
 *  3. 眼镜端结果以 `LinkProtocol.MARKER_PAGE_TOOL_RESULT` + JSON 上行（AsrPushServer 通道）；
 *  4. 手机端 AsrBridgeCoordinator 解析前缀后调 [onResult]，按 cbId 唤醒 [await]。
 *
 * 失败语义与 AiuiLinkActivity.syncToolQueues 一致：超时返回 null（不抛异常），
 * 链路写失败（sendCustomCmd 非 0）直接返回 null，不让 agent 等一个注定不来的答案。
 */
internal object AiuiPageToolBridge {
    private const val TAG = "AiuiPageToolBridge"

    /** 默认等待超时：大于眼镜端 executeTool 的 20s 上限，让真实错误有机会回传 */
    private const val DEFAULT_TIMEOUT_MS = 25_000L
    /** 等待队列深度：每个 cbId 理论上只收一帧，留 2 容量防竞态 */
    private const val QUEUE_CAPACITY = 2

    private val pending = ConcurrentHashMap<String, ArrayBlockingQueue<String>>()

    /**
     * 预建等待表（必须在下发 pagetool/pagetools **之前**调用）：
     * 消除「结果帧先于 await 到达」的竞态窗口 —— 上行链路（读线程）与发起线程并发，
     * 队列晚建一拍结果帧就会被当孤儿丢弃，agent 只能等到超时。
     */
    fun prepare(cbId: String) {
        pending.computeIfAbsent(cbId) { ArrayBlockingQueue(QUEUE_CAPACITY) }
    }

    /**
     * 阻塞等待某 cbId 的结果帧（JSON 文本）。
     * @return 结果 JSON；超时/中断/等待期间注册表被清（宿主关闭）返回 null
     */
    fun await(cbId: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val q = pending.computeIfAbsent(cbId) { ArrayBlockingQueue(QUEUE_CAPACITY) }
        val frame = try {
            q.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            null
        }
        if (frame == null) {
            // 超时即清理等待表：cbId 一次性（nanoTime 生成），迟到帧变孤儿被 onResult 丢弃，
            // 绝不能让第二个等待者命中「上一个调用方的迟到帧」
            pending.remove(cbId, q)
            Log.w(TAG, "await timeout: cbId=$cbId (${timeoutMs}ms)")
            return null
        }
        pending.remove(cbId, q)
        return frame
    }

    /** AsrBridgeCoordinator 解析到 PAGE_TOOL_RESULT 前缀后调用；无等待者的帧（诊断残留）直接丢弃 */
    fun onResult(json: String) {
        val cbId = runCatching { org.json.JSONObject(json).optString("cbId") }.getOrDefault("")
        val q = pending[cbId]
        if (q == null) {
            Log.i(TAG, "onResult: no waiter for cbId=$cbId, dropped")
            return
        }
        if (!q.offer(json)) Log.w(TAG, "onResult: queue full for cbId=$cbId (duplicate frame?)")
        Log.i(TAG, "onResult: cbId=$cbId woken, len=${json.length}")
    }
}
