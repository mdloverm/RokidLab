package com.rokidlab.phone.store

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * 手机端系统 TTS 播报（本机模式兜底，2026-12-02）。
 *
 * 背景：默认音色（""）的点播链路原本走眼镜端离线 TTS（tts_play 下发）。
 * 镜腿折叠自动切本机模式时 keepCxrLink=true 保留 SDK 链路 —— tts_play 照样
 * 送达眼镜并出声，与「本机模式 = 眼镜不参与」的语义冲突（真机 20:33:51 实测）。
 * 本机模式下默认音色回落手机系统 TTS（手机扬声器出声），云萌音色的
 * [VoiceBroadcast] 本来就只播手机、无需处理。
 *
 * 引擎懒初始化：TextToSpeech init 是异步回调，初始化完成前的 speak 调用把文本
 * 排进 [pending]，init 成功后自动补播 —— 首次点播不会静默丢失。
 */
object LocalTts {
    private const val TAG = "LocalTts"

    @Volatile
    private var tts: TextToSpeech? = null

    /** 引擎初始化完成前排队的第一条文本（init 成功后补播） */
    @Volatile
    private var pending: String? = null

    /**
     * 播报一段文本（手机扬声器，系统 TTS 引擎）。
     *
     * @return true = 已提交播报；false = 引擎初始化中（文本已排队，ready 后自动播）
     */
    fun speak(context: Context, text: String): Boolean {
        if (text.isBlank()) return true
        val engine = tts
        if (engine != null) return doSpeak(engine, text)
        synchronized(this) {
            // 双重检查：等锁期间别的线程可能已建好引擎
            tts?.let { return doSpeak(it, text) }
            pending = text
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val p = pending
                    pending = null
                    if (p != null) {
                        val e = tts
                        if (e != null) doSpeak(e, p)
                    }
                } else {
                    pending = null
                    Log.w(TAG, "system tts init failed: status=$status")
                }
            }
        }
        return false
    }

    /** 打断当前播报（含排队中未播的文本） */
    fun stop() {
        pending = null
        runCatching { tts?.stop() } // catch-ok: 引擎未初始化时中断尽力而为
    }

    private fun doSpeak(engine: TextToSpeech, text: String): Boolean {
        // 语种不显式 setLanguage：跟随系统默认（与系统语言一致；显式设 zh-CN 在
        // 仅装英文引擎的设备上反而 fail）。
        val r = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "local_${System.nanoTime()}")
        if (r != TextToSpeech.SUCCESS) Log.w(TAG, "speak rejected: code=$r")
        return r == TextToSpeech.SUCCESS
    }
}
