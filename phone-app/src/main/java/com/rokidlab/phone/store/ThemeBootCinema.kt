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
 * 主题开机动画宿主（2026-11-24）：
 * 只播主题包自带 cinema bundle（client.cinema.js + unit.json），由 [DshCinemaBootHost]
 * 用 WebView 原样加载主题自己的动画代码。主题没带这套资产 → 不播开机动画，
 * 直接进入聊天页；加载失败同样直接关闭，不再有原生复刻兜底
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
    LaunchedEffect(Unit) {
        if (themeBootPlayed) return@LaunchedEffect
        val active = withContext(Dispatchers.IO) {
            runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
        }.firstOrNull { it.id == com.rokidlab.phone.design.theme.BrewThemeManager.activeCustomId }
            ?: return@LaunchedEffect
        // 只认主题自带的原版动画资产；缺任一项=该主题没有开机动画 → 不播。
        val hasCinema = active.cinemaPath?.let { java.io.File(it).isFile } == true &&
            active.unitJsonPath?.let { java.io.File(it).isFile } == true
        if (!hasCinema) return@LaunchedEffect
        themeBootPlayed = true
        profile = active
        show = true
    }
    val p = profile
    if (show && p != null) {
        DshCinemaBootHost(
            profile = p,
            onDone = { show = false },
            onFallback = { show = false },
        )
    }
}

/** 主题开机动画「进程内只播一次」标记（会话语义 = 进程生命周期）。 */
private var themeBootPlayed = false
