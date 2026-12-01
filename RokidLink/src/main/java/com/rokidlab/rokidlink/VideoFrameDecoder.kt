package com.rokidlab.rokidlink

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer

/**
 * HUD 视频帧解码器（2026-11-26）：webm(VP9) → MediaCodec ByteBuffer → 灰度 Bitmap。
 *
 * 为什么不用 WebView `<video>` 浮层（旧方案已废弃）：
 *  - 独立 `TYPE_APPLICATION_OVERLAY` 窗口自带边框，且 HTML video 在部分眼镜内核上
 *    渲染出播放器海报/控件 —— 用户看到的「绿色边框 + 播放器界面」根因。
 *  - 新方案把帧交回 [HudOverlayController.HudView] 画布，与 image/text/dot 同一套
 *    坐标、缩放、mask/blend、expr 动画，天然无窗口边框。
 *
 * 为什么输出灰度（不是 RGB/alpha）：眼镜是单色绿屏，OS 按亮度映射墨档，alpha 无意义；
 * 取 YUV 的 Y 平面即可，省掉 YUV→RGB 全量换算。webm 的 VP9 alpha 透明区解码后 Y=0，
 * 在绿屏上「黑＝不发光＝视觉透明」，正好等价于透明背景。
 *
 * 🚨 为什么用 ByteBuffer 输出而不是 ImageReader/Surface（两次真机 SIGABRT 的教训）：
 *  - 眼镜 VP9 硬解 → ImageReader 时，`Image.planes[0].buffer` 可能是 nullptr
 *    （尤其 EOS 的空 buffer 被 render 到 surface 后产生坏 Image）。
 *    `getPlanes()` → `nativeCreatePlanes` → `NewDirectByteBuffer` 触发 JNI abort（SIGABRT），
 *    try-catch 抓不住 native abort，直接杀掉宿主 RokidLink 进程 → 链路断、宠物推不上去。
 *  - ByteBuffer 模式不接 surface、不碰 Image API：越界/格式不符只抛 Java 异常，
 *    可被 catch 兜住，最坏降级为占位框，绝不杀宿主 —— 这是本类的容错底线。
 *
 * 线程：解码跑在私有 HandlerThread（MediaCodec 需要 Looper），出帧后回调 [onFrame]
 * 由调用方切主线程 invalidate。解码失败/资源释放一律静默降级，不崩宿主。
 */
internal class VideoFrameDecoder(
    path: String,
    private val loop: Boolean,
    private val logTag: String,
    private val onFrame: () -> Unit,
) {
    /** 当前最新帧（解码线程写、主线程读，@Volatile 保证可见性） */
    @Volatile
    var bitmap: Bitmap? = null
        private set

    @Volatile
    private var released = false

    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0
    /** Y 平面行步长：INFO_OUTPUT_FORMAT_CHANGED 时从 KEY_STRIDE 读，缺省为 width */
    private var stride = 0
    private val thread = HandlerThread("hud-video-$logTag").apply { start() }
    private val handler = Handler(thread.looper)
    private val bufferInfo = MediaCodec.BufferInfo()
    /** 播放时间轴起点（uptimeMillis 基准，首帧出帧时对齐） */
    private var startAtMs = 0L
    /** 上一帧 PTS(ms)：时间戳全 0/回退时回落固定泵频 */
    private var lastPtsMs = 0L

    init {
        val ok = runCatching { setup(path) }.getOrElse {
            Log.w(logTag, "video decoder setup failed: ${it.message}")
            false
        }
        if (!ok) release()
    }

    private fun setup(path: String): Boolean {
        extractor.setDataSource(path)
        val track = (0 until extractor.trackCount).firstOrNull { i ->
            extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: run {
            Log.w(logTag, "video decoder: no video track in $path")
            return false
        }
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
        width = format.getInteger(MediaFormat.KEY_WIDTH)
        height = format.getInteger(MediaFormat.KEY_HEIGHT)
        if (width <= 0 || height <= 0) return false
        stride = width
        extractor.selectTrack(track)

        // 关键：configure 不传 surface → ByteBuffer 输出模式，绕开 ImageReader 的 JNI abort。
        val c = MediaCodec.createDecoderByType(mime)
        c.configure(format, null, null, 0)
        c.start()
        codec = c
        handler.post { pump() }
        Log.i(logTag, "video decoder started (ByteBuffer): ${width}x${height} mime=$mime loop=$loop")
        return true
    }

    /** 喂一帧 + 取一帧，非阻塞；循环调用由 handler.postDelayed 驱动 */
    private fun pump() {
        if (released) return
        val c = codec ?: return
        // 下一次泵的间隔：默认按 30fps 兜底；出帧时按 PTS 校准（见下方 renderDelay）
        var delayMs = PUMP_INTERVAL_MS
        try {
            val inIdx = c.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx >= 0) {
                c.getInputBuffer(inIdx)?.let { buf ->
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        c.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            when (val outIdx = c.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = c.outputFormat
                    val s = if (of.containsKey(MediaFormat.KEY_STRIDE)) {
                        of.getInteger(MediaFormat.KEY_STRIDE)
                    } else width
                    stride = if (s >= width) s else width
                }
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                else -> if (outIdx >= 0) {
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    // 只 decode 有效帧：EOS/空 buffer 绝不读（旧版把它 render 到 surface
                    // 产生坏 Image —— 两次 SIGABRT 的直接触发点）。
                    if (bufferInfo.size >= stride * height) {
                        c.getOutputBuffer(outIdx)?.let { buf ->
                            val px = grayPixels(buf, bufferInfo.offset, stride, 1, width, height)
                            // 自适应去背（2026-11-26）：ByteBuffer 丢 VP9 alpha，透明区被填成
                            // 不透明亮色 → 绿屏上就是「背景色」。取四角采样定基准色并置黑。
                            suppressBackground(px, width, height)
                            // 全黑帧不发布（2026-11-26）：切动作时新片段开头常有一两帧
                            // 全黑/淡入帧，直接画出来就是用户看到的「闪一下黑」。角色轮廓
                            // 必然有非黑像素，所以「整帧全黑」只可能是过渡帧 —— 保持上一帧。
                            if (px.any { (it and 0xFF) != 0 }) {
                                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                bmp.setPixels(px, 0, width, 0, 0, width, height)
                                bitmap = bmp
                                onFrame()
                                // 按 PTS 校准节奏（2026-11-26）：旧版固定 16ms 泵 → 不认时间戳，
                                // 30fps 的动画被当成 60fps 播 → 动作「一闪而过/不完整」。这里用
                                // 首帧对齐后的绝对时间轴算下一帧的显示时刻，慢了立刻追、快了等一等。
                                delayMs = ptsDelayMs(bufferInfo.presentationTimeUs)
                            }
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (eos) {
                        if (loop) {
                            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            c.flush()
                            stride = width // flush 后格式可能重协商
                            startAtMs = 0L // 循环回起点：时间轴重新对齐，否则第二轮会被判"迟到"全速播
                            lastPtsMs = 0L
                        } else {
                            released = true
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(logTag, "video pump failed: ${t.message}")
            released = true
        }
        if (!released) handler.postDelayed({ pump() }, delayMs)
    }

    /**
     * 依据 PTS 计算下一次泵的延迟（毫秒）—— 让播放速度与片源一致。
     *
     * 旧版固定 16ms 泵频且不看时间戳：30fps 的桌宠动作被按 ~60fps 播，用户看到的就是
     * 「动作一闪而过、不完整」。这里维护一条以首帧为原点的绝对时间轴：
     * target = startAtMs + pts，延迟 = target - now（解不出帧时立刻再泵去追进度）。
     * PTS 缺失/不递增（部分封装全 0）→ 回落固定 [PUMP_INTERVAL_MS]。
     */
    private fun ptsDelayMs(ptsUs: Long): Long {
        if (ptsUs <= 0L) return PUMP_INTERVAL_MS
        val ptsMs = ptsUs / 1000L
        if (ptsMs <= lastPtsMs) return PUMP_INTERVAL_MS
        lastPtsMs = ptsMs
        val now = SystemClock.uptimeMillis()
        if (startAtMs == 0L) startAtMs = now - ptsMs
        return (startAtMs + ptsMs - now).coerceIn(0L, MAX_FRAME_DELAY_MS)
    }

    /** 释放：关闭操作保持在解码线程执行，与 pump 串行（ByteBuffer 模式已无 Image 竞态，但保持收敛） */
    fun release() {
        if (released) return
        released = true
        if (thread.isAlive) {
            handler.post { releaseOnDecodeThread() }
        } else {
            releaseOnDecodeThread()
        }
    }

    private fun releaseOnDecodeThread() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
        codec = null
        runCatching { thread.quitSafely() }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        /** 约 30fps 泵频；实际帧率由视频 PTS 与解码器输出决定，这里只是取帧节奏上限 */
        private const val PUMP_INTERVAL_MS = 16L
        /** 单次泵的最大等待：解码严重落后时不至于卡死，宁可跳帧也要追上时间轴 */
        private const val MAX_FRAME_DELAY_MS = 250L

        /**
         * 自适应去背（2026-11-26，第二版）：把「与画面边框连通的统一底色」置成纯黑。
         *
         * 为什么需要：VP9 alpha webm 的透明通道在 BlockAdditional 里，MediaCodec 的
         * ByteBuffer 输出只给主画面 YUV —— 透明区被编码器填成了某个**不透明底色**
         * （实测这类 webm 带 ALPHA_MODE=1，ffmpeg 也提示 "ignoring alpha side data"）。
         * 直接取 Y 画出来，那块填充色在绿屏上就是用户看到的「暗灰色方块背景」。
         *
         * 判定（2026-11-26 真机：填充色 Y≈16，旧版 `bg < 40 不处理` 的保护反而放过了它）：
         * 1. 取四角 8×8 均值当基准 [bg]；四角互差 > 40 → 没有统一底色，不动；
         * 2. 中心 8×8 与 [bg] 几乎一致 → 整帧均匀（无主体），动它只会整屏抹黑，不动；
         * 3. 从边框出发做**连通填充**：只抹「与边框连通且亮度落在 bg±t」的像素。
         *    用连通性而不是全局阈值，角色内部恰好同亮度的暗部（头发/衣服）被轮廓包住，
         *    不会跟着被挖掉——这是旧版全局阈值做不到的。
         * 4. 容差 t = min(tol, max(6, bg/3))：底色很暗时收窄，避免吃掉角色暗部。
         *
         * 绿屏黑＝不发光＝视觉透明，所以 Outcome 就是把底色压到 0。纯函数、无 Android 依赖。
         */
        internal fun suppressBackground(
            px: IntArray,
            w: Int,
            h: Int,
            tol: Int = 26,
        ): IntArray {
            if (w <= 0 || h <= 0 || px.size < w * h) return px
            fun lum(i: Int): Int {
                val c = px[i]
                return (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3
            }
            val edge = minOf(8, w / 2, h / 2).coerceAtLeast(1)
            fun blockMean(x0: Int, y0: Int): Int {
                var sum = 0
                for (yy in y0 until y0 + edge) for (xx in x0 until x0 + edge) sum += lum(yy * w + xx)
                return sum / (edge * edge)
            }
            val corners = intArrayOf(
                blockMean(0, 0),
                blockMean(w - edge, 0),
                blockMean(0, h - edge),
                blockMean(w - edge, h - edge),
            )
            // 四角不一致：没有统一底色（满幅画面/复杂场景），不动
            if (corners.maxOrNull()!! - corners.minOrNull()!! > 40) return px
            val bg = corners.sum() / 4
            if (bg <= 2) return px // 本来就是纯黑：绿屏不发光，无需处理
            // 整帧均匀：中心与底色一致说明没有主体，抹黑只会毁掉画面
            val mid = blockMean((w - edge) / 2, (h - edge) / 2)
            if (kotlin.math.abs(mid - bg) <= 3) return px

            val t = minOf(tol, maxOf(6, bg / 3))
            val lo = (bg - t).coerceAtLeast(0)
            val hi = (bg + t).coerceAtMost(255)
            val visited = BooleanArray(w * h)
            val stack = IntArray(w * h)
            var top = 0
            fun push(x: Int, y: Int) {
                val i = y * w + x
                if (visited[i]) return
                val l = lum(i)
                if (l < lo || l > hi) return
                visited[i] = true
                stack[top++] = i
            }
            for (x in 0 until w) {
                push(x, 0)
                push(x, h - 1)
            }
            for (y in 0 until h) {
                push(0, y)
                push(w - 1, y)
            }
            while (top > 0) {
                val i = stack[--top]
                px[i] = 0xFF000000.toInt()
                val x = i % w
                val y = i / w
                if (x > 0) push(x - 1, y)
                if (x < w - 1) push(x + 1, y)
                if (y > 0) push(x, y - 1)
                if (y < h - 1) push(x, y + 1)
            }
            return px
        }

        /** ImageReader 来源（startOffset=0）的兼容重载，供单测使用 */
        internal fun grayPixels(
            yBuf: ByteBuffer,
            rowStride: Int,
            pixelStride: Int,
            w: Int,
            h: Int,
        ): IntArray = grayPixels(yBuf, 0, rowStride, pixelStride, w, h)

        /**
         * Y 平面 → 灰度 ARGB 纯函数（无 Android 依赖，单测可覆盖）。
         * 逐像素取 Y 值写 R=G=B、A=255：绿屏按亮度映射墨档，webm 透明区 Y=0 → 黑 → 不发光。
         * [startOffset] = Y 平面在 buffer 中的起始字节（ByteBuffer 模式取 bufferInfo.offset）。
         * 步长用 [rowStride]/[pixelStride] 而非 w —— 硬解输出的 Y 平面常带行对齐填充。
         */
        internal fun grayPixels(
            yBuf: ByteBuffer,
            startOffset: Int,
            rowStride: Int,
            pixelStride: Int,
            w: Int,
            h: Int,
        ): IntArray {
            val px = IntArray(w * h)
            val buf = yBuf.duplicate()
            for (row in 0 until h) {
                val base = startOffset + row * rowStride
                for (col in 0 until w) {
                    val lum = buf.get(base + col * pixelStride).toInt() and 0xFF
                    px[row * w + col] = (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
                }
            }
            return px
        }
    }
}
