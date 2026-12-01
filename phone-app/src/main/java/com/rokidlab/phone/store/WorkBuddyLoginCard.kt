package com.rokidlab.phone.store

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.llm.LlmRegistry
import com.rokidlab.phone.ai.llm.ProviderCatalog
import com.rokidlab.phone.ai.llm.ProviderConfig
import com.rokidlab.phone.ai.llm.ProviderStore
import com.rokidlab.phone.ai.workbuddy.WorkBuddyAuth
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.domain.AiConfig
import com.rokidlab.phone.glasses.AiChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WorkBuddy 原生 provider 登录卡（2026-11-29）。
 *
 * 不依赖电脑 / proot 网关：点「浏览器登录」→ 系统浏览器开 WorkBuddy 授权页 →
 * 用户在网页登录 → 本卡后台轮询 token → 存 Keystore → 「保存并使用」写入在线槽位。
 * 之后 LlmRegistry 检测到 WorkBuddy baseUrl 会自动注入身份头 + 用缓存 token。
 *
 * 放在 ProviderManagePage 的品牌列表最上方（登录态与普通 key 填法互斥：走 OAuth 的不填 key）。
 */
@Composable
internal fun WorkBuddyLoginCard(
    app: LabApplication,
    onActivated: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = try { app.cxrL } catch (e: Exception) { null }

    var loggedIn by remember { mutableStateOf(WorkBuddyAuth.isLoggedIn(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var countdown by remember { mutableStateOf(0) }

    // 登录态异步刷新：token 过期则在进入设置页时尝试静默刷新一次
    LaunchedEffect(Unit) {
        if (WorkBuddyAuth.isLoggedIn(ctx)) {
            withContext(Dispatchers.IO) { WorkBuddyAuth.refreshIfNeeded(ctx) }
        }
    }

    fun doLogin() {
        if (busy) return
        busy = true
        status = ctx.getString(R.string.workbuddy_status_polling)
        scope.launch {
            // ① 发起登录拿 authUrl（IO）
            val state = withContext(Dispatchers.IO) {
                runCatching { WorkBuddyAuth.startLogin() }
            }
            state.onFailure { e ->
                busy = false
                status = ""
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.workbuddy_err_login, e.message?.take(80).orEmpty()),
                    Toast.LENGTH_LONG,
                ).show()
            }.onSuccess { login ->
                // ② 系统浏览器打开授权页（主线程）
                withContext(Dispatchers.Main) {
                    runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(login.authUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure {
                        busy = false
                        status = ""
                        Toast.makeText(ctx, ctx.getString(R.string.workbuddy_err_login, "no browser"), Toast.LENGTH_LONG).show()
                    }
                }
                // ③ 轮询 token（每 2s，直到超时 5 分钟）
                val deadline = System.currentTimeMillis() + 5 * 60_000L
                var done = false
                while (System.currentTimeMillis() < deadline && !done) {
                    val remain = ((deadline - System.currentTimeMillis()) / 1000).toInt()
                    withContext(Dispatchers.Main) { countdown = remain }
                    val poll = withContext(Dispatchers.IO) {
                        runCatching { WorkBuddyAuth.pollLogin(login.state) }
                    }
                    poll.onSuccess { result ->
                        when (result) {
                            is WorkBuddyAuth.LoginResult.Ready -> {
                                WorkBuddyAuth.saveCredential(ctx, result.credential)
                                done = true
                                withContext(Dispatchers.Main) {
                                    loggedIn = true
                                    busy = false
                                    status = ""
                                    Toast.makeText(ctx, "WorkBuddy 登录成功", Toast.LENGTH_SHORT).show()
                                }
                            }
                            is WorkBuddyAuth.LoginResult.Pending -> { /* 继续轮询 */ }
                        }
                    }.onFailure {
                        // 网络抖动或 state 失效：先记录，继续轮询；真超时由 deadline 收口
                    }
                    if (!done) delay(2000)
                }
                if (!done) {
                    withContext(Dispatchers.Main) {
                        busy = false
                        status = ""
                        Toast.makeText(ctx, ctx.getString(R.string.workbuddy_err_timeout), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    fun saveAndUse() {
        val cred = WorkBuddyAuth.getCredential(ctx)
        if (cred == null) {
            loggedIn = false
            Toast.makeText(ctx, ctx.getString(R.string.workbuddy_err_timeout), Toast.LENGTH_SHORT).show()
            return
        }
        val base = WorkBuddyAuth.CHAT_BASE_URL
        val model = WorkBuddyAuth.DEFAULT_MODEL
        val key = cred.access
        // 与 ProviderManagePage.saveAndUse 同款双写：钥匙串 + 在线槽位
        ProviderStore.save(ctx, ProviderConfig("workbuddy", base, key, model))
        if (session != null) {
            session.setAiConfig(
                AiConfig(
                    baseUrl = base,
                    apiKey = key,
                    model = model,
                    mode = AiChannel.AI_MODE_CUSTOM,
                    quizInstruction = session.getOnlineAiConfig()?.quizInstruction.orEmpty(),
                ),
            )
        }
        onActivated?.invoke()
        Toast.makeText(
            ctx,
            ctx.getString(R.string.chat_settings_provider_saved, "WorkBuddy"),
            Toast.LENGTH_SHORT,
        ).show()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .border(1.dp, if (loggedIn) BrewChat else BrewBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProviderAvatar(
                id = "workbuddy",
                name = "W",
                accent = providerAccentOf("workbuddy"),
                circleSize = 36.dp,
                iconSize = 20.dp,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.workbuddy_title),
                    color = BrewTextBright,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(
                        if (loggedIn) R.string.workbuddy_subtitle_logged
                        else R.string.workbuddy_subtitle_login,
                    ),
                    color = if (loggedIn) BrewChat else BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 2,
                )
            }
        }

        if (busy) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (countdown > 0) {
                    stringResource(R.string.workbuddy_status_waiting, countdown)
                } else {
                    stringResource(R.string.workbuddy_status_polling)
                },
                color = BrewChat,
                fontSize = 12.sp,
            )
        }
        if (status.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(text = status, color = BrewMuted, fontSize = 11.sp)
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (loggedIn) {
                TextButton(onClick = {
                    WorkBuddyAuth.clear(ctx)
                    loggedIn = false
                    Toast.makeText(ctx, "已退出 WorkBuddy 登录", Toast.LENGTH_SHORT).show()
                }) {
                    Text(stringResource(R.string.workbuddy_btn_logout), color = BrewMuted, fontSize = 12.sp)
                }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { saveAndUse() },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrewChat, contentColor = BrewBg),
                ) {
                    Text(stringResource(R.string.workbuddy_btn_save_use), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            } else {
                Button(
                    onClick = { doLogin() },
                    enabled = !busy,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrewChat, contentColor = BrewBg),
                ) {
                    Text(stringResource(R.string.workbuddy_btn_login), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(text = stringResource(R.string.workbuddy_hint), color = BrewMuted, fontSize = 10.sp)
    }
}
