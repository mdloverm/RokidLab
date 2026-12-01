package com.rokidlab.phone.store

import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import com.rokidlab.phone.ai.llm.ProviderConfig
import com.rokidlab.phone.ai.llm.ProviderStore
import com.rokidlab.phone.ai.trae.TraeAuth
import com.rokidlab.phone.ai.trae.TraeProtocolAdapter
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Trae 原生 provider 登录卡（2026-11-29）。
 *
 * 与 WorkBuddyLoginCard 的机制差异：Trae 是**浏览器 OAuth 回调**，不是设备码轮询。
 * 授权成功后浏览器被 302 到 `auth_callback_url`，我们让它指向**本机回环**：
 *   ① 起一个只监听 `127.0.0.1` 的临时 ServerSocket（端口随机）；
 *   ② 授权 URL 里带 `auth_callback_url=http://127.0.0.1:<port>/authorize`；
 *   ③ 浏览器授权完跳回该地址，回调 query 里直接带 `refreshToken`；
 *   ④ 本卡接住这个请求 → 换 access token → 落盘。
 *
 * ⚠️ 手机与浏览器是同一台设备，所以 loopback 天然可达（不需要同机电脑、不需要端口转发）。
 * ⚠️ 回调必须**消费掉**：不读走请求直接关连接，浏览器会显示空白页，用户体验上像"卡死"。
 */
@Composable
internal fun TraeLoginCard(
    app: LabApplication,
    onActivated: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = try { app.cxrL } catch (e: Exception) { null }

    var loggedIn by remember { mutableStateOf(TraeAuth.isLoggedIn(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    // 进设置页时静默续期一次（token 到期就不必让用户重走浏览器）
    LaunchedEffect(Unit) {
        if (TraeAuth.isLoggedIn(ctx)) {
            withContext(Dispatchers.IO) { TraeAuth.refreshIfNeeded(ctx) }
            // 🔧 存量自愈（2026-11-29 真机反馈）：早期版本「授权成功」只存了凭据、
            //   没自动写 ProviderStore，于是对话页供应商面板里看不到 Trae 分组。
            //   这里补登记（只入钥匙串、不切当前槽位），让老用户升级后也能立刻看到。
            if (ProviderStore.get(ctx, "trae") == null) {
                val model = withContext(Dispatchers.IO) {
                    runCatching { TraeAuth.fetchModels() }.getOrNull()?.firstOrNull()?.id
                        ?: TraeProtocolAdapter.DEFAULT_MODEL
                }
                val key = TraeAuth.cachedAccessToken() ?: TraeAuth.getCredential(ctx)?.access
                if (!key.isNullOrBlank()) {
                    ProviderStore.save(
                        ctx,
                        ProviderConfig("trae", TraeProtocolAdapter.CHAT_BASE_URL, key, model),
                    )
                    onActivated?.invoke()
                    Log.i("TraeLoginCard", "healed missing provider entry, model=$model")
                }
            }
        }
    }

    fun doLogin() {
        if (busy) return
        busy = true
        status = ctx.getString(R.string.trae_status_waiting)
        scope.launch {
            val machineId = TraeAuth.randomHex16()
            val deviceId = TraeAuth.randomHex16()
            // 只绑回环：外部网络不可达，降低暴露面
            val server = runCatching {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            }.getOrNull()
            if (server == null) {
                busy = false
                status = ""
                Toast.makeText(ctx, ctx.getString(R.string.trae_err_login, "socket"), Toast.LENGTH_LONG).show()
                return@launch
            }
            try {
                val port = server.localPort
                val callbackUrl = "http://127.0.0.1:$port/authorize"
                val loginUrl = TraeAuth.buildLoginUrl(machineId, deviceId, callbackUrl)

                // ① 系统浏览器打开授权页（主线程）
                withContext(Dispatchers.Main) {
                    runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure {
                        busy = false
                        status = ""
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.trae_err_login, "no browser"),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }

                // ② 阻塞等回调（5 分钟）；超时由 soTimeout 收口
                val path = withContext(Dispatchers.IO) {
                    runCatching { awaitCallback(server, CALLBACK_TIMEOUT_MS) }
                }.getOrNull()

                if (path.isNullOrBlank()) {
                    busy = false
                    status = ""
                    Toast.makeText(ctx, ctx.getString(R.string.trae_err_timeout), Toast.LENGTH_LONG).show()
                    return@launch
                }

                // ③ 解析回调换 token + 拉目录 + **自动登记到钥匙串**（IO）
                //
                // ⚠️ 为什么授权成功就写 ProviderStore（2026-11-29 真机反馈补）：
                //   对话页的供应商面板只列 ProviderStore 里**已保存**的品牌，凭据单独存在
                //   trae_auth.xml 里是看不到的 —— 原实现要用户再点一次「保存并使用」才出现，
                //   实测用户授权成功后直接去看列表，结果 Trae 分组整块缺失，看起来像"没接上"。
                //   这里只写钥匙串、**不动在线槽位**：自动 setAiConfig 会打断用户正在进行的
                //   对话（比如他正在用 WorkBuddy 聊），切换必须由用户主动点按钮。
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val info = TraeAuth.parseCallback(path)
                            ?: error("回调缺少 refreshToken / userJwt")
                        val (access, nextRefresh, expiresAtMs) = TraeAuth.exchangeToken(info.refreshToken)
                        val (uid, nick, ent) = TraeAuth.fetchUserInfo(access)
                        val cred = TraeAuth.Credential(
                            access = access,
                            refresh = nextRefresh,
                            uid = uid.ifBlank { info.uid },
                            machineId = machineId,
                            deviceId = deviceId,
                            expiresAtMs = expiresAtMs,
                            nickname = nick.ifBlank { info.nickname },
                            enterpriseId = ent.ifBlank { info.enterpriseId },
                        )
                        TraeAuth.saveCredential(ctx, cred)
                        // 模型：官方目录第一条；目录拉不到也要登记（否则列表又整块消失），
                        // 用兜底常量，用户仍能在列表里看到并手动挑
                        val model = runCatching { TraeAuth.fetchModels() }.getOrNull()
                            ?.firstOrNull()?.id
                            ?: TraeProtocolAdapter.DEFAULT_MODEL
                        ProviderStore.save(
                            ctx,
                            ProviderConfig("trae", TraeProtocolAdapter.CHAT_BASE_URL, cred.access, model),
                        )
                        cred to model
                    }
                }
                result.onSuccess { (cred, model) ->
                    loggedIn = true
                    busy = false
                    status = ""
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.trae_login_ok, cred.nickname.ifBlank { cred.uid.takeLast(6) }),
                        Toast.LENGTH_SHORT,
                    ).show()
                    onActivated?.invoke()
                    Log.i("TraeLoginCard", "authorized & registered, model=$model")
                }.onFailure { e ->
                    busy = false
                    status = ""
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.trae_err_login, e.message?.take(80).orEmpty()),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                runCatching { server.close() }
            }
        }
    }

    fun saveAndUse() {
        val cred = TraeAuth.getCredential(ctx)
        if (cred == null) {
            loggedIn = false
            Toast.makeText(ctx, ctx.getString(R.string.trae_err_timeout), Toast.LENGTH_SHORT).show()
            return
        }
        // 模型：优先上游目录第一条（= 官方默认），拉不到才用兜底常量
        val model = runCatching { TraeAuth.fetchModels() }.getOrNull()
            ?.firstOrNull()?.id
            ?: TraeProtocolAdapter.DEFAULT_MODEL
        val base = TraeProtocolAdapter.CHAT_BASE_URL
        val key = cred.access
        // 与 ProviderManagePage.saveAndUse 同款双写：钥匙串 + 在线槽位
        ProviderStore.save(ctx, ProviderConfig("trae", base, key, model))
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
            ctx.getString(R.string.chat_settings_provider_saved, "Trae"),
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
                id = "trae",
                name = "T",
                accent = providerAccentOf("trae"),
                circleSize = 36.dp,
                iconSize = 20.dp,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.trae_title),
                    color = BrewTextBright,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(
                        if (loggedIn) R.string.trae_subtitle_logged else R.string.trae_subtitle_login,
                    ),
                    color = if (loggedIn) BrewChat else BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 2,
                )
            }
        }

        if (busy) {
            Spacer(Modifier.height(10.dp))
            Text(text = stringResource(R.string.trae_status_waiting), color = BrewChat, fontSize = 12.sp)
        }
        if (status.isNotBlank() && !busy) {
            Spacer(Modifier.height(6.dp))
            Text(text = status, color = BrewMuted, fontSize = 11.sp)
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (loggedIn) {
                TextButton(onClick = {
                    TraeAuth.clear(ctx)
                    loggedIn = false
                    Toast.makeText(ctx, "已退出 Trae 登录", Toast.LENGTH_SHORT).show()
                }) {
                    Text(stringResource(R.string.trae_btn_logout), color = BrewMuted, fontSize = 12.sp)
                }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { saveAndUse() },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrewChat, contentColor = BrewBg),
                ) {
                    Text(stringResource(R.string.trae_btn_save_use), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            } else {
                Button(
                    onClick = { doLogin() },
                    enabled = !busy,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BrewChat, contentColor = BrewBg),
                ) {
                    Text(stringResource(R.string.trae_btn_login), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(text = stringResource(R.string.trae_hint), color = BrewMuted, fontSize = 10.sp)
    }
}

/** 回调等待上限：浏览器里手机号验证码登录 + 首次跳转，5 分钟足够 */
private const val CALLBACK_TIMEOUT_MS = 5 * 60_000

/**
 * 阻塞等一次回环回调，返回 path（含 query）。浏览器侧要收到一个正常页面，
 * 否则用户会以为"授权后卡住了"。
 */
private fun awaitCallback(server: ServerSocket, timeoutMs: Int): String {
    server.soTimeout = timeoutMs
    server.accept().use { socket ->
        socket.soTimeout = 5_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val requestLine = reader.readLine().orEmpty() // 形如 `GET /authorize?refreshToken=… HTTP/1.1`
        val path = requestLine.split(" ").getOrNull(1).orEmpty()

        val html = """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>授权完成</title></head>
            <body style="font-family:system-ui,-apple-system,sans-serif;background:#12100e;color:#f5efe6;
                         display:flex;align-items:center;justify-content:center;height:100vh;margin:0">
              <div style="text-align:center;padding:24px">
                <div style="font-size:44px">✅</div>
                <h2 style="margin:16px 0 8px">授权完成</h2>
                <p style="color:#a89b8c;font-size:14px;margin:0">请返回 RokidLab 继续</p>
              </div>
            </body></html>
        """.trimIndent()
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().apply {
            write(header.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
        return path
    }
}
