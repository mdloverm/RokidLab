package com.rokidlab.phone.store

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.R
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewShapeLarge
import com.rokidlab.phone.design.BrewTextBright

/**
 * 聊天输入框「长按语音输入」—— 用**安卓系统自带**的语音识别引擎把说话转成文字填进输入框。
 *
 * ## 兼容性口径（2026-12-06 与用户对齐：要求绝大部分手机支持）
 * 安卓只提供接口不自带引擎，引擎随 ROM：小米（讯飞内核）/OPPO/vivo/荣耀/华为 都带。
 * 兜底链（漏斗从好用到难看）：
 *  ① [SpeechRecognizer] 进程内识别（本项目采用的唯一**自动**路径——不弹全屏、有部分结果）；
 *  ② [RecognizerIntent.ACTION_RECOGNIZE_SPEECH] 系统识别弹窗（引擎不在但系统注册了识别服务）；
 *  ③ 两级都没有 → 如实 Toast「没有可用的语音识别引擎」（不为长尾接云端 ASR，
 *     按项目口径「不为不存在的问题加代码」，真机统计证明需要时再立 commit）。
 *
 * ## 生命周期纪律
 * SpeechRecognizer 必须成对 create/destroy：本类把 destroy 收口在 [destroy]，
 * onResults/onError 后立即自毁，外层 Composable 的 DisposableEffect 也会兜底——
 * 不释放会在部分 ROM 上泄漏麦克风（状态栏常驻小绿点）。
 */
internal class ChatVoiceInput(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null

    /** 识别中不再重复 start（长按抖动/弹窗未关完时连点） */
    var running: Boolean = false
        private set

    /**
     * 开始监听。结果通过回调返回：
     *  - [onPartial] 部分结果（边说边显示；可能是空串开头）
     *  - [onDone] 最终文本（null = 用户没说话/没识别到内容，含 ERROR_NO_MATCH/TIMEOUT）
     *  - [onError] 引擎级失败（权限突然被收、引擎崩溃等），消息已本地化可直接展示
     */
    fun start(
        onPartial: (String) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (running) return
        destroy()
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            onError(context.getString(R.string.chat_voice_unavailable))
            return
        }
        recognizer = sr
        running = true
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (text.isNotBlank()) onPartial(text)
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                running = false
                destroy()
                onDone(text.ifEmpty { null })
            }

            override fun onError(error: Int) {
                running = false
                destroy()
                onError(messageFor(error))
                onDone(null)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        sr.startListening(intent)
    }

    /** 释放识别器（幂等）——所有退出路径都要走到这里，否则麦克风指示灯不灭 */
    fun destroy() {
        running = false
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    /**
     * 「松开手指」→ 停止收音，让引擎把已收到的音频收尾成最终结果。
     *
     * 与 [destroy] 的区别：destroy 是放弃（不给结果），stopListening 是**正常收尾**——
     * 引擎随后回调 onResults/onError。这是「按住说话、松手出字」的关键一步：
     * 不调它就只能干等引擎的静音超时（约 5 秒），用户会看到「没有听清」。
     *
     * ⚠️ 部分 ROM（含个别小米/讯飞版本）在 stopListening 后仍可能不回调，
     * 调用方（UI 层）必须配一个总超时兜底，不能只等回调。
     */
    fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    /** 错误码 → 用户能懂的一句话（错误③口径：原因 + 下一步） */
    private fun messageFor(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            context.getString(R.string.chat_voice_silent)
        SpeechRecognizer.ERROR_NO_MATCH ->
            context.getString(R.string.chat_voice_failed)
        else ->
            context.getString(R.string.chat_voice_failed)
    }

    companion object {

        /** 本机有没有可用的系统识别引擎（口袋判据，UI 据此决定走 ① 还是 ②/③） */
        fun isEngineAvailable(context: Context): Boolean =
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

        /** 系统识别弹窗 Intent（兜底②）；null = 这台机连弹窗都拉不起来（兜底③） */
        fun systemDialogIntent(): Intent? =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "")
            }
    }
}

/**
 * 语音输入进行中的**内联**状态条（⚠️ 不能用 Dialog/Popup）。
 *
 * 🚨 2026-12-06 真机教训：第一版做成了 `Dialog`，结果「长按说话」永远识别不到内容 ——
 * Dialog 是**独立窗口**，一弹出输入框所在窗口就失去触摸焦点，外层用来检测「手指松开」
 * 的 pointerInput 直接被取消 ⇒ 松手事件丢失 ⇒ 引擎只能干等静音超时 ⇒ 用户看到
 * 「没有听清」。任何「按住说话、松手结束」的交互都必须留在同一窗口内渲染。
 *
 * 视觉走 Lab 全局规范（边框 1dp / 圆角 BrewShapeLarge / padding 16dp，见 UI-DESIGN.md §1.3/§1.4）。
 */
@Composable
internal fun ChatVoiceListeningBar(
    partial: String,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(BrewShapeLarge)
            .background(BrewPanel)
            .border(1.dp, BrewBorder, shape = BrewShapeLarge)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Mic,
            contentDescription = null,
            tint = BrewChat,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            // 没说出口时显示「正在听，松开结束」，说了之后实时替换为部分识别文本
            text = partial.ifBlank { ctx.getString(R.string.chat_voice_listening_title) },
            color = if (partial.isBlank()) BrewMuted else BrewTextBright,
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable { onCancel() }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = stringResource(R.string.chat_voice_cancel), color = BrewMuted, fontSize = 12.sp)
        }
    }
}
