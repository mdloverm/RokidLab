package com.rokidlab.phone.ai

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.rokidlab.phone.permission.PermissionBridge
import com.rokidlab.phone.store.ChatAttachments
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机系统相机拍照通道（本机模式 / 无眼镜时让 AI 看到现实世界）。
 *
 * ## 为什么不用包名匹配
 *
 * 各品牌相机包名都不一样（`com.android.camera` / `com.huawei.camera` /
 * `com.sec.android.app.camera` / `com.oplus.camera` …），写死任何一组都会在别的
 * 机型上失效。这里走系统标准契约：
 *  - 拍照取图：`MediaStore.ACTION_IMAGE_CAPTURE` + `EXTRA_OUTPUT`（由系统按默认相机分发）；
 *  - 拉起逻辑在 [PhoneCameraActivity]（透明 Activity，可接收拍照结果），本对象负责阻塞等待。
 *
 * ## 与 ChatScreen 的 TakePicture 是同一套协议
 *
 * `ActivityResultContracts.TakePicture` 内部就是发 `ACTION_IMAGE_CAPTURE` + 可写 Uri，
 * 所以这里同样只依赖系统 intent，不做任何包名硬编码；Uri 复用 [ChatAttachments.newCameraOutput]
 * 的 FileProvider 输出文件。
 */
internal object PhoneCameraCapture {
    private const val TAG = "PhoneCameraCapture"

    /** 留给用户取景/拍照的时间上限 */
    private const val CAPTURE_TIMEOUT_MS = 120_000L

    sealed interface Outcome {
        /** 拍到并已压缩成 JPEG（长边 ≤1280，quality 85，与聊天附件同一压缩口径） */
        class Captured(val jpeg: ByteArray) : Outcome

        /** 用户取消 / 返回键退出相机 */
        data object Cancelled : Outcome

        /** 系统找不到任何可处理拍照 intent 的相机应用 */
        data object NoCamera : Outcome

        data object Busy : Outcome

        data class Failed(val reason: String) : Outcome
    }

    private class Waiter(val id: String, val uri: Uri) {
        val latch = CountDownLatch(1)
        @Volatile var status: Int = STATUS_PENDING
        @Volatile var reason: String = ""
        @Volatile var done: Boolean = false
    }

    private const val STATUS_PENDING = 0
    private const val STATUS_OK = 1
    private const val STATUS_CANCELLED = 2
    private const val STATUS_NO_CAMERA = 3
    private const val STATUS_FAILED = 4

    private val seq = AtomicInteger(0)

    /** 同一时刻只允许一次拍照（工具执行可并发，相机 Activity 通道是单例） */
    @Volatile
    private var waiter: Waiter? = null

    /**
     * 调起手机系统相机拍一张照并阻塞等待结果（工具线程调用，最长 [waitMs]）。
     *
     * 必须在有 UI 可拉起时调用（前台或在悬浮窗豁免下）；否则返回 [Outcome.Failed]
     * 并给出可操作提示，而不是静默失败。
     */
    fun capture(context: Context, waitMs: Long = CAPTURE_TIMEOUT_MS): Outcome {
        val appCtx = context.applicationContext
        if (!PermissionBridge.canLaunchUi(appCtx)) {
            return Outcome.Failed("打不开手机相机：App 当前不在前台，请回到 Rokid Lab 后再让我拍照。")
        }
        val w: Waiter
        synchronized(this) {
            val existing = waiter
            if (existing != null && !existing.done) return Outcome.Busy
            val uri = ChatAttachments.newCameraOutput(appCtx)
                ?: return Outcome.Failed("准备相机输出文件失败，请稍后重试。")
            w = Waiter("cam-${System.currentTimeMillis()}-${seq.incrementAndGet()}", uri)
            waiter = w
        }
        return try {
            appCtx.startActivity(PhoneCameraActivity.createIntent(appCtx, w.id, w.uri))
            val done = w.latch.await(waitMs, TimeUnit.MILLISECONDS)
            when {
                !done -> {
                    Log.w(TAG, "capture timeout after ${waitMs}ms (id=${w.id})")
                    Outcome.Failed("等待拍照超时，请重试。")
                }
                w.status == STATUS_NO_CAMERA -> Outcome.NoCamera
                w.status == STATUS_FAILED -> Outcome.Failed(w.reason.ifBlank { "打开手机相机失败，请重试。" })
                w.status != STATUS_OK -> Outcome.Cancelled
                else -> readCaptured(appCtx, w.uri)
            }
        } catch (e: SecurityException) {
            // 后台启动 Activity 被 BAL 拦截（静默丢弃/抛异常都可能）→ 给可操作提示
            Log.w(TAG, "capture launch blocked: ${e.javaClass.simpleName}: ${e.message}")
            Outcome.Failed("打不开手机相机：请回到 Rokid Lab 页面后再让我拍照。")
        } catch (e: Exception) {
            Log.w(TAG, "capture launch failed: ${e.javaClass.simpleName}: ${e.message}")
            Outcome.NoCamera
        } finally {
            synchronized(this) {
                if (waiter?.id == w.id) waiter = null
            }
            // 拍照输出文件读过即用，清掉 cache 里的原图（ChatAttachments.readImage 会把压缩图另存）
            runCatching { ChatAttachments.cleanupCameraOutput(appCtx, w.uri) }
        }
    }

    private fun readCaptured(ctx: Context, uri: Uri): Outcome {
        val picked = ChatAttachments.readImage(ctx, uri)
            ?: return Outcome.Failed("照片读取失败，请重拍一次。")
        val jpeg = runCatching { Base64.decode(picked.base64Jpeg, Base64.DEFAULT) }.getOrNull()
        if (jpeg == null || jpeg.isEmpty()) return Outcome.Failed("照片解码失败，请重拍一次。")
        return Outcome.Captured(jpeg)
    }

    /** 由 [PhoneCameraActivity] 在拿到拍照结果后回填（主线程/任意线程均可） */
    fun deliverResult(id: String?, ok: Boolean) {
        complete(id, if (ok) STATUS_OK else STATUS_CANCELLED)
    }

    /** 用户中途退出/应用被销毁等未拿到结果的情形：按取消处理，释放等待方 */
    fun deliverAbort(id: String?) {
        complete(id, STATUS_CANCELLED)
    }

    fun deliverNoCamera(id: String?) {
        complete(id, STATUS_NO_CAMERA)
    }

    fun deliverError(id: String?, reason: String) {
        complete(id, STATUS_FAILED, reason)
    }

    private fun complete(id: String?, status: Int, reason: String = "") {
        synchronized(this) {
            val w = waiter ?: return
            if (id == null || w.id != id || w.done) return
            w.done = true
            w.status = status
            w.reason = reason
            w.latch.countDown()
        }
    }
}
