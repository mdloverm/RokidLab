package com.rokidlab.phone.store

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 主题开机动画宿主（2026-11-24 / 2026-12-13 扩展）：
 * 主题包自带两类开机资产，任一命中即播：
 *  1. three.js cinema bundle（client.cinema.js + unit.json）→ [DshCinemaBootHost]；
 *  2. HTML/CSS 开屏（splash.html + splash.css + assets）→ [DshHtmlSplashBootHost]
 *     （Endfield 等主题走这条，dsh 桌面端同样是注入首帧渲染）。
 * 都没有 → 不播开机动画，直接进入聊天页；加载失败同样直接关闭，不做原生复刻兜底
 * （用户 2026-11-24 明确要求：删掉内置复刻动画，主题没带就是没有）。
 *
 * 进程内只播一次；无激活主题不播。触发逻辑放独立文件，避免 ChatModule 方法体顶到
 * ART 校验器上限（此前 VerifyError 教训）。
 */
@Composable
internal fun ThemeBootHost() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf<ThemeProfile?>(null) }
    var useCinema by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (themeBootPlayed) return@LaunchedEffect
        val active = withContext(Dispatchers.IO) {
            runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
        }.firstOrNull { it.id == com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId }
            ?: return@LaunchedEffect
        // cinema 通道要求 cinema.js + unit.json 同时存在；否则看 HTML splash 通道。
        val hasCinema = active.cinemaPath?.let { java.io.File(it).isFile } == true &&
            active.unitJsonPath?.let { java.io.File(it).isFile } == true
        val hasSplash = !hasCinema && active.splashPath?.let { java.io.File(it).isFile } == true
        if (!hasCinema && !hasSplash) return@LaunchedEffect
        themeBootPlayed = true
        useCinema = hasCinema
        profile = active
        show = true
    }
    val p = profile
    if (show && p != null) {
        if (useCinema) {
            DshCinemaBootHost(
                profile = p,
                onDone = { show = false },
                onFallback = { show = false },
            )
        } else {
            DshHtmlSplashBootHost(profile = p, onDone = { show = false })
        }
    }
}

/** 主题开机动画「进程内只播一次」标记（会话语义 = 进程生命周期）。 */
private var themeBootPlayed = false
