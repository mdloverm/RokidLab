package com.rokidlab.phone.settings

import com.rokidlab.phone.R
import com.rokidlab.phone.design.*
import com.rokidlab.phone.store.ChatStateHolder
import com.rokidlab.phone.util.LogCollector
import com.rokidlab.phone.util.RomFingerprint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/** 问题反馈提交的目标仓库（不是商店注册表，是 App 本体仓库的 Issue 区） */
private const val BUGREPO_OWNER = "dlover1314"
private const val BUGREPO = "RokidLab"
private const val BUG_IMAGE_DIR = "issue-images"
/** 错误日志塞进 issue body 的上限（Gitee issue body 太长会被截断/拒绝，取最近的） */
private const val MAX_LOG_CHARS = 6000
/** 单张截图上传上限：Gitee contents API 约 1MB 门槛，留余量 */
private const val MAX_IMAGE_BYTES = 900 * 1024
/** 最多附带截图数 */
internal const val BUG_REPORT_MAX_IMAGES = 3

/**
 * 统一问题反馈页（2026-12-06 用户拍板：合并原「导出日志」+「导出兼容性诊断」两张卡）。
 *
 * 用户写一段文字描述 + 可选截图（最多 3 张）→ 直推 Gitee Issue
 * （`dlover1314/RokidLab`），开发者方便随时回查；提交体**自动附带**
 * 兼容性诊断报告与最近的错误日志（这正是原来两个导出入口的内容，
 * 用户不再需要手动分享文件来回传）。
 *
 * 兜底：Gitee 提交失败（无网/令牌权限/限流）→ 「导出文件分享」把同样的内容
 * 打成文本走系统分享，链路退化为原来的手动分享，不把用户卡死。
 */
@Composable
internal fun BugReportScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)

    var description by remember { mutableStateOf("") }
    var images by remember { mutableStateOf(listOf<File>()) }
    var thumbs by remember { mutableStateOf(listOf<Bitmap?>()) }
    var submitting by remember { mutableStateOf(false) }
    var resultOk by remember { mutableStateOf(false) }
    var resultMsg by remember { mutableStateOf<String?>(null) }

    // 选图即拷贝：OpenDocument 的读权限是瞬时的，当场落到 cacheDir 才安全
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ctx.cacheDir, "bugreport").apply { mkdirs() }
                    val f = File(dir, "img_${System.currentTimeMillis()}.jpg")
                    ctx.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { output -> input.copyTo(output) }
                    } ?: return@runCatching null
                    f
                }.getOrNull()
            }
            if (saved == null) {
                resultOk = false
                resultMsg = ctx.getString(R.string.bug_report_image_failed)
            } else {
                images = (images + saved).takeLast(BUG_REPORT_MAX_IMAGES)
                thumbs = images.map { BugReportUploader.decodeSampled(it, 160) }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BrewBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        ModuleHeader(
            title = ctx.getString(R.string.bug_report),
            subtitle = ctx.getString(R.string.bug_report_desc),
            color = BrewCoral,
        )
        Spacer(modifier = Modifier.height(20.dp))

        // ── 问题描述 ──
        Text(ctx.getString(R.string.bug_report_desc_title), color = BrewText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(BrewPanel)
                .border(1.dp, BrewBorder, RoundedCornerShape(8.dp))
                .padding(10.dp),
        ) {
            BasicTextField(
                value = description,
                onValueChange = { description = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                singleLine = false,
                maxLines = 12,
                textStyle = TextStyle(color = BrewText, fontSize = 13.sp, lineHeight = 19.sp),
                decorationBox = { inner ->
                    if (description.isEmpty()) {
                        Text(ctx.getString(R.string.bug_report_hint), color = BrewMuted, fontSize = 12.sp)
                    }
                    inner()
                },
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(ctx.getString(R.string.bug_report_auto_note), color = BrewMuted, fontSize = 11.sp)
        Spacer(modifier = Modifier.height(16.dp))

        // ── 截图（可选）──
        Text(
            ctx.getString(R.string.bug_report_images, images.size, BUG_REPORT_MAX_IMAGES),
            color = BrewText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            images.forEachIndexed { i, f ->
                Box(modifier = Modifier.size(72.dp)) {
                    val bm = thumbs.getOrNull(i)
                    if (bm != null) {
                        Image(
                            bitmap = bm.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).border(1.dp, BrewBorder, RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                    }
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = ctx.getString(R.string.bug_report_remove_image),
                        tint = BrewText,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(20.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(BrewBg.copy(alpha = 0.8f))
                            .clickable {
                                images = images.filterIndexed { idx, _ -> idx != i }
                                thumbs = thumbs.filterIndexed { idx, _ -> idx != i }
                            },
                    )
                }
            }
            if (images.size < BUG_REPORT_MAX_IMAGES) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(BrewPanel)
                        .border(1.dp, BrewBorder, RoundedCornerShape(8.dp))
                        .clickable {
                            imagePicker.launch(arrayOf("image/jpeg", "image/png", "image/webp"))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = ctx.getString(R.string.bug_report_add_image), tint = BrewMuted)
                }
            }
        }
        Spacer(modifier = Modifier.height(20.dp))

        BrutalButton(
            label = if (submitting) ctx.getString(R.string.bug_report_submitting) else ctx.getString(R.string.bug_report_submit),
            color = BrewCoral,
            enabled = !submitting,
            onClick = {
                if (description.isBlank()) {
                    resultOk = false
                    resultMsg = ctx.getString(R.string.bug_report_need_desc)
                    return@BrutalButton
                }
                submitting = true
                resultMsg = null
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        BugReportUploader.submit(ctx, description.trim(), images)
                    }
                    submitting = false
                    resultOk = r.ok
                    resultMsg = if (r.ok) ctx.getString(R.string.bug_report_success, r.issueUrl ?: "") else ctx.getString(R.string.bug_report_failed, r.message)
                }
            },
        )
        Spacer(modifier = Modifier.height(10.dp))

        // 备用出口：Gitee 不可达/令牌权限不足时，同样的内容走系统分享（原导出链路的退化形态）
        BrutalButton(
            label = ctx.getString(R.string.bug_report_export),
            color = BrewInfo,
            enabled = !submitting,
            onClick = {
                runCatching {
                    val report = BugReportUploader.composePlainReport(ctx, description.trim(), images.map { it.name })
                    val intent = LogCollector.createTextShareIntent(ctx, "RokidLab_Feedback", report)
                    if (intent != null) {
                        ctx.startActivity(android.content.Intent.createChooser(intent, ctx.getString(R.string.bug_report)))
                    } else {
                        resultOk = false
                        resultMsg = ctx.getString(R.string.bug_report_failed, "export")
                    }
                }
            },
        )

        resultMsg?.let { msg ->
            Spacer(modifier = Modifier.height(14.dp))
            Text(msg, color = if (resultOk) BrewSuccess else BrewWarning, fontSize = 12.sp)
        }
        Spacer(modifier = Modifier.height(48.dp))
    }
}

// ── 上传实现 ──

internal class BugReportResult(val ok: Boolean, val issueUrl: String?, val message: String)

internal object BugReportUploader {
    private const val TAG = "BugReport"

    /** 提交：传图 → 拼 body → 建 Issue。任何一步失败都返回 ok=false，不抛。 */
    suspend fun submit(ctx: Context, description: String, images: List<File>): BugReportResult =
        withContext(Dispatchers.IO) {
            try {
                val imageUrls = images.mapNotNull { f ->
                    runCatching { uploadImage(f) }
                        .onFailure { Log.w(TAG, "image upload skipped: ${f.name}", it) }
                        .getOrNull()
                }
                val title = buildTitle(description)
                val body = buildBody(ctx, description, imageUrls)
                // ⚠️ Gitee 建 Issue 的端点是 /repos/{owner}/issues + 表单参数 repo
                //（2026-12-06 实测：/repos/{owner}/{repo}/issues 会 400，
                //  JSON body 也不吃——必须 application/x-www-form-urlencoded，201 验证通过）
                val resp = httpForm(
                    "$GITEE_API_BASE/repos/$BUGREPO_OWNER/issues?access_token=$GITEE_TOKEN",
                    "POST",
                    mapOf("repo" to BUGREPO, "title" to title, "body" to body),
                )
                if (resp.first !in 200..299) {
                    Log.e(TAG, "issue create failed: ${resp.first} ${resp.second.take(300)}")
                    return@withContext BugReportResult(false, null, "HTTP ${resp.first}: ${resp.second.take(160)}")
                }
                val issueUrl = runCatching { JSONObject(resp.second).getString("html_url") }.getOrNull()
                BugReportResult(true, issueUrl, "created")
            } catch (e: Exception) {
                LogCollector.e(TAG, "bug report submit failed", e)
                BugReportResult(false, null, e.message ?: e.javaClass.simpleName)
            }
        }

    /** 纯文本报告（备用导出/分享用），内容与 issue body 同源。 */
    fun composePlainReport(ctx: Context, description: String, imageNames: List<String>): String = buildString {
        appendLine("—— RokidLab 用户反馈 ——")
        appendLine()
        appendLine("【问题描述】")
        appendLine(description.ifBlank { "（用户未填写）" })
        if (imageNames.isNotEmpty()) {
            appendLine()
            appendLine("【截图】${imageNames.joinToString("、")}（文件以系统分享为准）")
        }
        appendLine()
        runCatching { RomFingerprint.compatReport(ctx) }.getOrNull()?.let { appendLine(it); appendLine() }
        recentAiTraceText().takeIf { it.isNotBlank() }?.let {
            appendLine("【最近 AI 过程】")
            appendLine(it)
            appendLine()
        }
        appendLine("【最近错误日志】")
        appendLine(LogCollector.getErrorLogText().takeLast(MAX_LOG_CHARS))
    }

    /**
     * 最近一轮 AI 的「过程」摘要（2026-12-17：计划模式卡死排障加的）。
     *
     * 为什么需要：反馈里的「最近错误日志」只收 ERROR 级（LogCollector.e），而 AI 工具
     * 循环的关键节点（计划模式轮、工具被审批闸门拒、轮次/预算额度、计划续做…）全部走
     * android.util.Log 的 info —— 用户导一次反馈只能看到 ADB / 链路错误，与 AI 毫无关系，
     * 定位不了"卡在哪一轮"。过程步骤（AgentStep）本来就随消息在内存里，拍成文本零成本，
     * 却能把"卡住"落到具体轮次、工具名与状态上。空串 = 没有可拍的过程（新装 / 未聊过）。
     */
    private fun recentAiTraceText(maxSteps: Int = 12): String = runCatching {
        val msg = ChatStateHolder.messages.lastOrNull { !it.isUser && it.trace.isNotEmpty() }
            ?: return@runCatching ""
        buildString {
            append("planMode=").append(ChatStateHolder.currentSessionPlanMode())
            append(" · 步数=").append(msg.trace.size)
            append(" · 正文=").append(msg.content.length).append("字")
            append(" · 状态=").append(
                when {
                    msg.failed -> "失败"
                    msg.partial -> "半截"
                    else -> "正常"
                },
            )
            appendLine()
            msg.trace.takeLast(maxSteps).forEach { s ->
                append("- [").append(s.kind.name).append("] ")
                append(s.title.ifBlank { "-" })
                append(" <").append(s.state.name).append(">")
                val d = s.detail.replace('\n', ' ').trim()
                if (d.isNotEmpty()) append(" :: ").append(d.take(160))
                appendLine()
            }
        }
    }.getOrNull().orEmpty()

    private fun buildTitle(description: String): String {
        val firstLine = description.lineSequence().firstOrNull()?.trim().orEmpty()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
        val core = if (firstLine.isBlank()) stamp else firstLine.take(40)
        return "[App反馈] $core"
    }

    private fun buildBody(ctx: Context, description: String, imageUrls: List<String>): String = buildString {
        appendLine("## 问题描述")
        appendLine()
        appendLine(description.ifBlank { "（用户未填写）" })
        if (imageUrls.isNotEmpty()) {
            appendLine()
            appendLine("## 截图")
            imageUrls.forEach { appendLine("![screenshot]($it)") }
        }
        appendLine()
        appendLine("## 设备与兼容性诊断")
        appendLine("```")
        runCatching { RomFingerprint.compatReport(ctx) }.getOrNull()?.let { appendLine(it) }
        appendLine("```")
        appendLine()
        recentAiTraceText().takeIf { it.isNotBlank() }?.let {
            appendLine("## 最近 AI 过程")
            appendLine("```")
            appendLine(it)
            appendLine("```")
            appendLine()
        }
        appendLine("## 最近错误日志")
        appendLine("```")
        appendLine(LogCollector.getErrorLogText().takeLast(MAX_LOG_CHARS))
        appendLine("```")
    }

    /**
     * 单图上传到仓库 `issue-images/`（contents API）。
     * 解码后按 1280px 上限重采样 + JPEG 逐档压缩到 [MAX_IMAGE_BYTES] 内，
     * 返回 markdown 可用的 raw 直链；失败抛异常由调用方跳过该图（不阻塞整个反馈）。
     */
    private fun uploadImage(file: File): String {
        val bitmap = decodeSampled(file, 1280) ?: throw IllegalStateException("decode failed: ${file.name}")
        val bytes = compressJpeg(bitmap)
        val name = "${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.jpg"
        val path = "$BUG_IMAGE_DIR/$name"
        val putBody = JSONObject()
            .put("message", "[Auto] bug report image $name")
            .put("content", Base64.getEncoder().encodeToString(bytes))
        val resp = httpJson(
            "$GITEE_API_BASE/repos/$BUGREPO_OWNER/$BUGREPO/contents/$path?access_token=$GITEE_TOKEN",
            "POST",
            putBody.toString(),
        )
        if (resp.first !in 200..299) throw IllegalStateException("image upload HTTP ${resp.first}")
        val json = JSONObject(resp.second)
        val content = json.optJSONObject("content")
        val download = content?.optString("download_url").orEmpty()
        if (download.isNotBlank()) return download
        return "https://gitee.com/$BUGREPO_OWNER/$BUGREPO/raw/master/$path"
    }

    private fun compressJpeg(bitmap: Bitmap): ByteArray {
        var bmp = bitmap
        var quality = 85
        while (true) {
            val buf = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, buf)
            val bytes = buf.toByteArray()
            if (bytes.size <= MAX_IMAGE_BYTES) return bytes
            if (quality > 45) {
                quality -= 20
            } else {
                // 已经压到最低质量还超限 → 缩一半尺寸再来
                val w = (bmp.width / 2).coerceAtLeast(1)
                val h = (bmp.height / 2).coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                if (scaled === bmp && w == 1 && h == 1) return bytes  // 极端兜底：1×1 都超就放弃约束
                bmp = scaled
                quality = 80
            }
        }
    }

    /** 采样解码：inSampleSize 按 [maxDim] 算，OOM 安全。 */
    internal fun decodeSampled(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun httpJson(urlStr: String, method: String, body: String?): Pair<Int, String> {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
        if (body != null) {
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream).use { it.write(body) }
        }
        val code = conn.responseCode
        val text = if (code in 200..299) conn.inputStream.bufferedReader().readText()
        else conn.errorStream?.bufferedReader()?.readText() ?: "Unknown"
        conn.disconnect()
        return code to text
    }

    /**
     * 表单编码请求（建 Issue 专用）：Gitee 该端点只吃
     * application/x-www-form-urlencoded，JSON 一律 400。
     */
    private fun httpForm(urlStr: String, method: String, fields: Map<String, String>): Pair<Int, String> {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.doOutput = true
        val form = fields.entries.joinToString("&") {
            val k = java.net.URLEncoder.encode(it.key, "UTF-8")
            val v = java.net.URLEncoder.encode(it.value, "UTF-8")
            "$k=$v"
        }
        OutputStreamWriter(conn.outputStream).use { it.write(form) }
        val code = conn.responseCode
        val text = if (code in 200..299) conn.inputStream.bufferedReader().readText()
        else conn.errorStream?.bufferedReader()?.readText() ?: "Unknown"
        conn.disconnect()
        return code to text
    }
}
