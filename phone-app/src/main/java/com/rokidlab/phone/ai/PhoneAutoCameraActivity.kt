package com.rokidlab.phone.ai

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.rokidlab.phone.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera2 自动拍照页（本机模式「说拍照 / 点拍照」默认路径）。
 *
 * 为什么不用系统相机 App：`ACTION_IMAGE_CAPTURE` 只能打开厂商相机界面，必须**手动按快门**；
 * 也无法可靠地替它按快门（无障碍/坐标点击各品牌 UI 不同）。这里直接用 Camera2 驱动摄像头硬件：
 * 打开预览 → 等自动对焦稳定（或 1.5s 兜底）→ 自动触发一次 STILL_CAPTURE → 取 JPEG 字节返回。
 * 全程不依赖任何品牌相机包名。
 *
 * 权限：`CAMERA` 运行时权限首次会弹系统授权框；拒绝则由 [PhoneCameraCapture] 回退到
 * 系统相机 App（手动快门），功能不丢。
 *
 * ⚠️ 不要加 noHistory：切到权限框/可能的最小化过程中会被销毁，结果回不来。
 */
class PhoneAutoCameraActivity : Activity() {

    companion object {
        private const val TAG = "PhoneAutoCamera"
        private const val EXTRA_ID = "req_id"
        private const val REQ_PERMISSION = 4202

        /** 预览出帧后至少等这么久再拍，避免刚打开就拍到全黑/未曝光画面 */
        private const val MIN_CAPTURE_DELAY_MS = 400L

        /** 对焦兜底：最多等这么久，不管对焦状态如何都强制拍一张 */
        private const val FOCUS_FALLBACK_MS = 1500L

        /** 触发快门后等 JPEG 的上限 */
        private const val CAPTURE_RESULT_TIMEOUT_MS = 4000L

        fun createIntent(ctx: Context, id: String): Intent =
            Intent(ctx, PhoneAutoCameraActivity::class.java).apply {
                putExtra(EXTRA_ID, id)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
    }

    private var reqId: String? = null
    @Volatile
    private var delivered = false

    private var textureView: TextureView? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: android.media.ImageReader? = null
    private var previewSurface: Surface? = null
    private var characteristics: CameraCharacteristics? = null
    private var previewStartMs: Long = 0L
    private val capturing = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reqId = intent.getStringExtra(EXTRA_ID)
        // 重建（被系统回收/旋转等）后不重新开相机：旧请求已经不可恢复，直接作废
        if (savedInstanceState != null || reqId == null) {
            finishWithAbort()
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERMISSION)
            return
        }
        buildUiAndOpen()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSION) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            buildUiAndOpen()
        } else {
            delivered = true
            PhoneCameraCapture.deliverPermissionDenied(reqId)
            finish()
        }
    }

    private fun buildUiAndOpen() {
        val root = FrameLayout(this)
        val preview = TextureView(this)
        root.addView(
            preview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // 底部一行提示（不拦截点击）；文字走双语资源
        val hint = TextView(this).apply {
            text = getString(R.string.phone_camera_auto_capturing)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x80000000.toInt())
            gravity = Gravity.CENTER
            textSize = 15f
            setPadding(24, 12, 24, 12)
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = 64 },
        )
        setContentView(root)
        textureView = preview
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        if (preview.isAvailable) openCamera()
    }

    private fun openCamera() {
        if (cameraDevice != null || delivered) return
        val thread = HandlerThread("auto-camera").also { it.start() }
        backgroundThread = thread
        backgroundHandler = Handler(thread.looper)
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = manager.cameraIdList
            if (ids.isEmpty()) {
                failAndFinish(null, noCamera = true)
                return
            }
            // 优先后摄；没有后摄就用任意可用镜头（不依赖包名，只问系统相机硬件）
            val chosen = ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.first()
            characteristics = manager.getCameraCharacteristics(chosen)
            manager.openCamera(chosen, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    configureSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "camera disconnected")
                    failAndFinish("相机连接中断，请重试。")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "camera error code=$error")
                    failAndFinish("相机打开失败（错误码 $error），请重试。")
                }
            }, backgroundHandler)
        } catch (e: SecurityException) {
            Log.w(TAG, "openCamera security: ${e.message}")
            delivered = true
            PhoneCameraCapture.deliverPermissionDenied(reqId)
            finish()
        } catch (e: Exception) {
            Log.w(TAG, "openCamera failed: ${e.javaClass.simpleName}: ${e.message}")
            failAndFinish(e.message ?: "打开相机失败")
        }
    }

    private fun configureSession(camera: CameraDevice) {
        val chars = characteristics ?: run {
            failAndFinish("相机参数不可用")
            return
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run {
            failAndFinish("相机输出能力不可用")
            return
        }
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        if (jpegSizes.isEmpty()) {
            failAndFinish("相机不支持拍照输出")
            return
        }
        val jpegSize = pickJpegSize(jpegSizes)
        try {
            val reader = android.media.ImageReader.newInstance(
                jpegSize.width,
                jpegSize.height,
                ImageFormat.JPEG,
                2,
            )
            imageReader = reader
            reader.setOnImageAvailableListener({ r ->
                val image = try {
                    r.acquireLatestImage()
                } catch (e: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    if (bytes.isNotEmpty() && !delivered) {
                        delivered = true
                        PhoneCameraCapture.deliverJpeg(reqId, bytes)
                        runOnUiThread { finish() }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "read jpeg failed: ${e.message}")
                    failAndFinish("照片读取失败，请重试。")
                } finally {
                    runCatching { image.close() }
                }
            }, backgroundHandler)

            val preview = textureView?.surfaceTexture?.let { Surface(it) } ?: run {
                failAndFinish("预览窗口不可用")
                return
            }
            previewSurface = preview
            val surfaces = listOf(preview, reader.surface)
            @Suppress("DEPRECATION")
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    startPreview(camera, session, preview)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    failAndFinish("相机会话创建失败，请重试。")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.w(TAG, "configure session failed: ${e.javaClass.simpleName}: ${e.message}")
            failAndFinish("相机配置失败，请重试。")
        }
    }

    private fun startPreview(
        camera: CameraDevice,
        session: CameraCaptureSession,
        preview: Surface,
    ) {
        val chars = characteristics ?: return
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            applyAfMode(builder, chars)
            previewStartMs = SystemClock.uptimeMillis()
            session.setRepeatingRequest(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        if (capturing.get() || delivered) return
                        val elapsed = SystemClock.uptimeMillis() - previewStartMs
                        if (elapsed < MIN_CAPTURE_DELAY_MS) return
                        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                        // 无 AF 上报（定焦镜头）或已对焦 ⇒ 立即拍；否则等兜底定时或下一帧
                        val focused = afState == null ||
                            afState == CaptureResult.CONTROL_AF_STATE_INACTIVE ||
                            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                            afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                        if (focused) triggerStillCapture(camera)
                    }
                },
                backgroundHandler,
            )
            // 兜底：最多等 FOCUS_FALLBACK_MS，无论对焦是否收敛都强制拍
            backgroundHandler?.postDelayed({
                if (!capturing.get() && !delivered) triggerStillCapture(camera)
            }, FOCUS_FALLBACK_MS)
        } catch (e: Exception) {
            Log.w(TAG, "startPreview failed: ${e.javaClass.simpleName}: ${e.message}")
            failAndFinish("相机预览失败，请重试。")
        }
    }

    private fun applyAfMode(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return
        when {
            modes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            modes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        }
    }

    private fun triggerStillCapture(camera: CameraDevice) {
        if (!capturing.compareAndSet(false, true)) return
        val session = captureSession
        val reader = imageReader
        val chars = characteristics
        if (session == null || reader == null || chars == null) {
            capturing.set(false)
            return
        }
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            previewSurface?.let { builder.addTarget(it) }
            applyAfMode(builder, chars)
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(chars))
            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: android.hardware.camera2.CaptureFailure,
                    ) {
                        failAndFinish("按下快门失败，请重试。")
                    }
                },
                backgroundHandler,
            )
            backgroundHandler?.postDelayed({
                if (!delivered) failAndFinish("拍照超时，请重试。")
            }, CAPTURE_RESULT_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "still capture failed: ${e.javaClass.simpleName}: ${e.message}")
            failAndFinish("拍照失败，请重试。")
        }
    }

    /** 从 JPEG 输出尺寸里挑一个最接近 1280 长边且不超过 1920 的，控制图片体积与清晰度平衡 */
    private fun pickJpegSize(sizes: List<Size>): Size {
        val capped = sizes.filter { maxOf(it.width, it.height) <= 1920 }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.minByOrNull { size ->
            val longEdge = maxOf(size.width, size.height)
            kotlin.math.abs(longEdge - 1280)
        } ?: sizes.first()
    }

    private fun jpegOrientation(chars: CameraCharacteristics): Int {
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val deviceDegrees = when (deviceRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return if (front) {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            windowManager.defaultDisplay.rotation
        }
    }

    private fun failAndFinish(reason: String?, noCamera: Boolean = false) {
        if (delivered) return
        delivered = true
        runOnUiThread {
            if (noCamera) {
                PhoneCameraCapture.deliverNoCamera(reqId)
            } else {
                PhoneCameraCapture.deliverError(reqId, reason ?: "打开相机失败")
            }
            finish()
        }
    }

    private fun finishWithAbort() {
        delivered = true
        PhoneCameraCapture.deliverAbort(reqId)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null
        if (!delivered) PhoneCameraCapture.deliverAbort(reqId)
    }
}
