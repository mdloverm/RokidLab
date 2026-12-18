package com.rokidlab.phone.ai

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log

/**
 * 透明拍照中转页：自己不带任何界面，只负责替后台工具线程向系统相机发
 * `ACTION_IMAGE_CAPTURE` 并把结果回填给 [PhoneCameraCapture]。
 *
 * 为什么必须有这一个 Activity：
 *  - 相机拍照必须经过 `startActivityForResult` 才能拿回「用户是否真拍了」；
 *  - AI 工具是在后台线程执行的，不能直接拿 Activity 结果 → 用本页做中转，
 *    工具线程在 [PhoneCameraCapture.capture] 里阻塞等结果。
 *
 * ⚠️ **不能**加 `noHistory`：切到相机后系统会立刻销毁 noHistory 页面，结果就回不来了。
 * 主题用透明（[com.rokidlab.phone.R.style.Theme_RokidLabPhone_Transparent]），
 * 生命周期极短，退出即 finish。
 */
class PhoneCameraActivity : Activity() {

    companion object {
        private const val TAG = "PhoneCameraActivity"
        private const val EXTRA_ID = "req_id"
        private const val EXTRA_URI = "out_uri"
        private const val REQ_CAPTURE = 4101

        fun createIntent(ctx: Context, id: String, uri: Uri): Intent =
            Intent(ctx, PhoneCameraActivity::class.java).apply {
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_URI, uri)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
    }

    private var reqId: String? = null
    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reqId = intent.getStringExtra(EXTRA_ID)
        // 重建（被系统回收/旋转等）后不重新开相机：旧请求已经不可恢复，直接作废
        if (savedInstanceState != null) {
            PhoneCameraCapture.deliverAbort(reqId)
            finish()
            return
        }
        val uri = readUriExtra()
        val id = reqId
        if (id == null || uri == null) {
            PhoneCameraCapture.deliverAbort(id)
            finish()
            return
        }
        // 系统标准拍照契约：交给系统解析默认相机应用（各品牌包名不同也统一生效）
        val capture = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(capture, REQ_CAPTURE)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no camera app handles ACTION_IMAGE_CAPTURE")
            delivered = true
            PhoneCameraCapture.deliverNoCamera(id)
            finish()
        } catch (e: Exception) {
            Log.w(TAG, "start camera failed: ${e.javaClass.simpleName}: ${e.message}")
            delivered = true
            PhoneCameraCapture.deliverError(id, e.message ?: e.javaClass.simpleName)
            finish()
        }
    }

    private fun readUriExtra(): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_URI)
        }
    }.getOrNull()

    @Deprecated("Activity 结果回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        delivered = true
        PhoneCameraCapture.deliverResult(reqId, resultCode == RESULT_OK)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!delivered) PhoneCameraCapture.deliverAbort(reqId)
    }
}
