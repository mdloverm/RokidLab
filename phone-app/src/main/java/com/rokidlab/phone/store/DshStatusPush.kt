package com.rokidlab.phone.store

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.dsh.DshStatusDriver
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.ai.session.ProjectionCheckpointCache
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.domain.AiConfig
import com.rokidlab.phone.util.LogCollector
import java.io.File
import java.util.concurrent.Executors

/**
 * native status adapter 的 Android 薄壳（阶段 B 第一批，2026-11-24）。
 *
 * [DshStatusDriver]（纯 JVM）负责折叠与推送语义；本壳负责三件 Android 事：
 * 1. **串行队列**：SessionLog 观察者在**写路径锁内**被派发（不得阻塞），重放又是
 *    全文件解析（千行级）——两者都丢进单线程执行器排队做，观察者本身只入队。
 * 2. **checkpoint 落盘**：`filesDir/projection_cache/`（[ProjectionCheckpointCache] 的
 *    首个真实驱动方；C-M7 落机制时"无驱动方"的欠账在此补上）。
 * 3. **主线程折转**：push 出口走 [DshThemePush.pushProjection]（内部已折主线程），
 *    执行器线程直接调即可。
 *
 * 会话身份：观察者拿到的是写日志的 SessionLog 实例，sessionId 取自文件名
 * （[SessionLog.sessionId]）——record 本身不带会话身份。
 *
 * 接线点（⚠️ ChatModule 已到 ART 方法体上限，VerifyError 教训——ChatModule 内一行都
 * 别多放，所以只在 `LaunchedEffect(sending)` 那一行**原地改写**，其余逻辑全在本文件）：
 * - [onSendingEdge] ← ChatScreen `LaunchedEffect(sending)` 原行改写：ensureInit + 发轮沿
 *   广告上下文窗口；
 * - 观察者在 [ensureInit] 时注册。
 */
internal object DshStatusPush {

    private const val TAG = "DshStatusPush"

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "dsh-status-adapter") }

    /** @Volatile：观察者线程读、主线程写；null = 尚未拿到存储根（ensureInit 未跑），暂不落盘。 */
    @Volatile
    private var cache: ProjectionCheckpointCache? = null

    private var driver: DshStatusDriver? = null

    /**
     * ChatScreen `LaunchedEffect(sending)` 的原行改写入口（不发轮也调）：
     * 幂等初始化 + 发轮沿广告窗口。初始化放这里而不是 LaunchedEffect(Unit)，是为了
     * ChatModule 零净增行——首轮必然经过 sending 上升沿，初始化时序足够。
     */
    fun onSendingEdge(sending: Boolean, app: LabApplication, ctx: Context) {
        ensureInit(ctx.filesDir)
        if (!sending) return
        runCatching {
            advertiseActiveContextWindow(app.cxrL.getAiConfig(), ctx)
        }
    }

    /** 进聊天页初始化（幂等）：给存储根，创建驱动并注册 SessionLog 观察者。 */
    fun ensureInit(filesDir: File) {
        synchronized(this) {
            if (driver != null) return
            val cacheObj = ProjectionCheckpointCache(ProjectionCheckpointCache.dirFor(filesDir))
            cache = cacheObj
            val driverObj = DshStatusDriver(
                push = { key, valueJson, seq -> DshThemePush.pushProjection(key, valueJson, seq) },
                saveCheckpoint = { sessionId, rows ->
                    runCatching { cacheObj.save(sessionId, rows) }
                },
                loadHistory = { sessionId ->
                    SessionLog(SessionLog.fileFor(filesDir, sessionId)).read()
                },
                // 投影失败可观测（2026-12-12）：单 key 折叠失败粘性可见但不拖垮其它 key
                // （DshStatusDriver 逐 key 隔离的另一半——失败必须进 App 内日志面板，
                // 否则"别的 key 照常推、坏 key 悄悄停更"无从察觉）。回调在本执行器线程
                // 触发（onRecord / coldReplay 均入队），LogCollector.record 自带同步。
                onFailure = { sessionId, failures ->
                    for (f in failures) {
                        Log.w(TAG, "projection '${f.key}' fold failed at seq ${f.seq} (session $sessionId)", f.error)
                        LogCollector.w(
                            TAG,
                            "投影 '${f.key}' 折叠失败 seq=${f.seq}（会话 $sessionId）：${f.error.message ?: f.error.javaClass.simpleName}" +
                                " —— 该键此后停更（粘性），其余键不受影响",
                            f.error,
                        )
                    }
                },
            )
            driver = driverObj
            // 观察者只入队（SessionLog 契约：不得阻塞写路径）；串行执行器保证
            // 重放与增量驱动不交错。
            SessionLog.addAppendObserver { log, record ->
                executor.execute {
                    runCatching { driverObj.onRecord(log.sessionId(), record) }
                }
            }
        }
    }

    /**
     * 发轮沿广告上下文窗口：当前模型配置 → 能力表 contextWindow（0=未知 → 推 `{}`）。
     *
     * 如实声明：本地 Ollama 手填 `options.num_ctx` 的覆盖在这里看不到（那要拿到请求时
     * 的 localParams）——广告的是 Ollama 自报/内置表的窗口，与真实请求窗口可能差一档；
     * 官方 `request/context` 事件级广告要等事件流立项，本处是"发轮时刻的能力表快照"。
     * `capabilities()` 明确标注不发网络请求、可在主线程调；ctx 传给 CapabilityCache
     * （与 ChatScreen PendingAttachBar 的同目的既有计算同源）。
     */
    fun advertiseActiveContextWindow(cfg: AiConfig?, ctx: Context? = null) {
        if (cfg == null) return
        val window = runCatching { LlmRegistry.capabilities(cfg, ctx).contextWindow }.getOrDefault(0)
        driverOrNull()?.advertiseContextWindow(window.takeIf { it > 0 })
    }

    private fun driverOrNull(): DshStatusDriver? = synchronized(this) { driver }
}
