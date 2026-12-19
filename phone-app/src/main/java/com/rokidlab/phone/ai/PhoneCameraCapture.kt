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
 * 手机拍照通道（本机模式 / 无眼镜时让 AI 看到现实世界）。
 *
 * ## 两级策略：先自动拍，再回退系统相机
 *
 *  1. **自动拍（默认）**：[PhoneAutoCameraActivity] 用 Camera2 直接驱动摄像头硬件，
 *     打开预览 → 等对焦/稳定 → 自动按快门，全程不需要用户点任何按钮。
 *     走 `CameraManager` + `CameraCharacteristics.LENS_FACING_BACK` 选择镜头，
 *     **不依赖任何品牌相机包名**（厂商相机 App 叫什么名字与此无关）。
 *  2. **回退系统相机（手动快门）**：没有 CAMERA 权限（用户拒绝授权）、相机被占用或
 *     个别机型 Camera2 打不开时，回退到 [PhoneCameraActivity] + `ACTION_IMAGE_CAPTURE`
 *     由系统解析默认相机 App；同样不写死包名。用户至少还能手动拍。
 *
 * 两条路径产物都是 JPEG **字节**（自动拍由 ImageReader 直出；系统相机读回后压缩），
 * 返回给工具线程，不落公共相册、不需要存储权限。
 */
internal object PhoneCameraCapture {
    private const val TAG = "PhoneCameraCapture"

    /** 留给用户取景/拍照的时间上限（回退系统相机时用户要手动按快门） */
    private const val CAPTURE_TIMEOUT_MS = 120_000L

    /** 自动拍整条链路（权限/打开/对焦/出图）的时间上限 */
    private const val AUTO_TIMEOUT_MS = 20_000L

    sealed interface Outcome {
        /** 拍到并编码成 JPEG */
        class Captured(val jpeg: ByteArray) : Outcome

        /** 用户取消（自动拍按返回键 / 系统相机取消） */
        data object Cancelled : Outcome

        /** 找不到任何可用的相机（无后摄也无前摄 / 无系统相机 App） */
        data object NoCamera : Outcome

        data object Busy : Outcome

        data class Failed(val reason: String) : Outcome
    }

    private const val STATUS_PENDING = 0
    private const val STATUS_OK = 1
    private const val STATUS_CANCELLED = 2
    private const val STATUS_NO_CAMERA = 3
    private const val STATUS_FAILED = 4
    private const val STATUS_PERMISSION_DENIED = 5

    private class Waiter(val id: String, val uri: Uri?) {
        val latch = CountDownLatch(1)
        @Volatile var status: Int = STATUS_PENDING
        @Volatile var reason: String = ""
        @Volatile var jpeg: ByteArray? = null
        @Volatile var done: Boolean = false
    }

    private val seq = AtomicInteger(0)

    /** 同一时刻只允许一次拍照（相机通道是单例；避免两个 Activity 抢相机） */
    @Volatile
    private var waiter: Waiter? = null

    /**
     * 拍一张照并阻塞等待结果（工具线程 / IO 协程调用）。
     *
     * 必须在有 UI 可拉起时调用（前台或在悬浮窗豁免下）；否则返回 [Outcome.Failed]
     * 并给出可操作提示，而不是静默失败。
     */
    fun capture(context: Context, waitMs: Long = CAPTURE_TIMEOUT_MS): Outcome {
        val appCtx = context.applicationContext
        if (!PermissionBridge.canLaunchUi(appCtx)) {
            return Outcome.Failed("打不开手机相机：App 当前不在前台，请回到 Rokid Lab 后再让我拍照。")
        }
        // 第一级：Camera2 自动拍照（无需手动点快门）
        val auto = runAuto(appCtx)
        if (auto is Outcome.Captured || auto === Outcome.Cancelled || auto === Outcome.Busy) {
            return auto
        }
        // 第二级兜底：返回 Cancelled 之外都回退系统相机（手动快门），保证功能可用
        Log.i(TAG, "auto capture unavailable ($auto), fallback to system camera")
        return runSystem(appCtx, waitMs)
    }

    // ── 自动拍（Camera2） ──

    private fun runAuto(appCtx: Context): Outcome {
        val w = startWaiter(null) ?: return Outcome.Busy
        return try {
            try {
                appCtx.startActivity(PhoneAutoCameraActivity.createIntent(appCtx, w.id))
            } catch (e: SecurityException) {
                Log.w(TAG, "auto launch blocked: ${e.javaClass.simpleName}: ${e.message}")
                return Outcome.Failed("打不开手机相机：请回到 Rokid Lab 页面后再让我拍照。")
            } catch (e: Exception) {
                Log.w(TAG, "auto launch failed: ${e.javaClass.simpleName}: ${e.message}")
                return Outcome.Failed(e.message ?: "打开相机失败")
            }
            val done = w.latch.await(AUTO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            when {
                !done -> {
                    Log.w(TAG, "auto capture timeout")
                    Outcome.Failed("等待拍照超时，请重试。")
                }
                w.status == STATUS_OK -> w.jpeg?.takeIf { it.isNotEmpty() }
                    ?.let { Outcome.Captured(it) }
                    ?: Outcome.Failed("照片生成失败，请重试。")
                w.status == STATUS_CANCELLED -> Outcome.Cancelled
                w.status == STATUS_NO_CAMERA -> Outcome.NoCamera
                w.status == STATUS_PERMISSION_DENIED -> Outcome.Failed("没有相机权限")
                else -> Outcome.Failed(w.reason.ifBlank { "打开手机相机失败，请重试。" })
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Outcome.Failed("拍照被中断，请重试。")
        } finally {
            endWaiter(w)
        }
    }

    // ── 回退系统相机（ACTION_IMAGE_CAPTURE，手动快门） ──

    private fun runSystem(appCtx: Context, waitMs: Long): Outcome {
        val uri = ChatAttachments.newCameraOutput(appCtx)
            ?: return Outcome.Failed("准备相机输出文件失败，请稍后重试。")
        val w = startWaiter(uri) ?: return Outcome.Busy
        return try {
            appCtx.startActivity(PhoneCameraActivity.createIntent(appCtx, w.id, w.uri ?: uri))
            val done = w.latch.await(waitMs, TimeUnit.MILLISECONDS)
            when {
                !done -> {
                    Log.w(TAG, "system capture timeout after ${waitMs}ms")
                    Outcome.Failed("等待拍照超时，请重试。")
                }
                w.status == STATUS_NO_CAMERA -> Outcome.NoCamera
                w.status == STATUS_FAILED -> Outcome.Failed(w.reason.ifBlank { "打开手机相机失败，请重试。" })
                w.status != STATUS_OK -> Outcome.Cancelled
                else -> readCaptured(appCtx, uri)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "system capture blocked: ${e.javaClass.simpleName}: ${e.message}")
            Outcome.Failed("打不开手机相机：请回到 Rokid Lab 页面后再让我拍照。")
        } catch (e: Exception) {
            Log.w(TAG, "system capture failed: ${e.javaClass.simpleName}: ${e.message}")
            Outcome.NoCamera
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Outcome.Failed("拍照被中断，请重试。")
        } finally {
            endWaiter(w)
            runCatching { ChatAttachments.cleanupCameraOutput(appCtx, uri) }
        }
    }

    private fun readCaptured(ctx: Context, uri: Uri): Outcome {
        val picked = ChatAttachments.readImage(ctx, uri)
            ?: return Outcome.Failed("照片读取失败，请重拍一次。")
        val jpeg = runCatching { Base64.decode(picked.base64Jpeg, Base64.DEFAULT) }.getOrNull()
        if (jpeg == null || jpeg.isEmpty()) return Outcome.Failed("照片解码失败，请重拍一次。")
        return Outcome.Captured(jpeg)
    }

    private fun startWaiter(uri: Uri?): Waiter? {
        synchronized(this) {
            val existing = waiter
            if (existing != null && !existing.done) return null
            val w = Waiter("cam-${System.currentTimeMillis()}-${seq.incrementAndGet()}", uri)
            waiter = w
            return w
        }
    }

    private fun endWaiter(w: Waiter) {
        synchronized(this) {
            if (waiter?.id == w.id) waiter = null
        }
    }

    // ── PhoneAutoCameraActivity / PhoneCameraActivity 回填入口 ──

    /** 自动拍成功：ImageReader 直出的 JPEG 字节 */
    fun deliverJpeg(id: String?, jpeg: ByteArray) {
        synchronized(this) {
            val w = waiter ?: return
            if (id == null || w.id != id || w.done) return
            w.jpeg = jpeg
            w.done = true
            w.status = STATUS_OK
            w.latch.countDown()
        }
    }

    /** 系统相机回填：RESULT_OK 与否（JPEG 由输出 Uri 读取） */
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

    fun deliverPermissionDenied(id: String?) {
        complete(id, STATUS_PERMISSION_DENIED)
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
