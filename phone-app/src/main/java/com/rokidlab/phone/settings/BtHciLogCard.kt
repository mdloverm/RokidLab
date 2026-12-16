package com.rokidlab.phone.settings

import com.rokidlab.phone.R
import com.rokidlab.phone.design.*
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.platform.LabHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "BtHciLogCard"

/**
 * AOSP 标准键：Settings.Secure.BLUETOOTH_HCI_LOG —— 开发者选项
 * 「启用蓝牙 HCI 信息收集日志」的落盘处。开启后蓝牙栈逐包写 btsnoop +
 * vendor HAL（qhci）逐包刷 logcat。改写后需蓝牙栈重启（关/开蓝牙）才生效。
 */
private const val HCI_LOG_KEY = "bluetooth_hci_log"

/**
 * 开发者模式 · 蓝牙 HCI 逐包日志开关（2026-12-15）。
 *
 * 背景：真机排障发现测试机 HCI 逐包日志处于开启态，vendor.qti.qhci 每秒数百条
 * 把 logcat 缓冲冲到只剩几秒留存（历史日志考古不可行），本身也有持续开销。
 * 本卡提供状态实测 + 一键开关；默认关闭（跟随系统态显示，不主动代开）。
 *
 * 权限模型：bluetooth_hci_log 是 secure 设置，写它需要 WRITE_SECURE_SETTINGS
 * （signature 级，只能 adb 授权，见 manifest 注释）。未授权时显示指引 +
 * 系统开发者选项深链兜底，不让用户困在「点了没反应」。
 */
@Composable
internal fun BtHciLogCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var hciOn by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var canWrite by remember { mutableStateOf(false) }
    var needGrant by remember { mutableStateOf(false) }
    var restartHint by remember { mutableStateOf(false) }

    fun readState() {
        canWrite = ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        hciOn = try {
            Settings.Secure.getInt(ctx.contentResolver, HCI_LOG_KEY, 0) == 1
        } catch (e: Exception) {
            Log.w(TAG, "read $HCI_LOG_KEY failed: ${e.message}")
            false
        }
        loaded = true
    }

    LaunchedEffect(Unit) { readState() }

    Column {
        SettingsCard(
            title = ctx.getString(R.string.devtools_hci_log_title),
            content = when {
                !loaded -> ctx.getString(R.string.route_probing)
                hciOn -> ctx.getString(R.string.devtools_hci_log_state_on)
                else -> ctx.getString(R.string.devtools_hci_log_state_off)
            },
            color = if (hciOn) BrewWarning else BrewTeal,
            onClick = {
                LabHaptics.tap(ctx)
                scope.launch {
                    if (!canWrite) {
                        needGrant = true
                        return@launch
                    }
                    val target = !hciOn
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            Settings.Secure.putInt(ctx.contentResolver, HCI_LOG_KEY, if (target) 1 else 0)
                        }.onFailure { Log.w(TAG, "putInt failed: ${it.message}") }
                            .isSuccess
                    }
                    if (ok) {
                        // 回读确认：secure put 不抛异常 ≠ 落盘生效，别拿写入返回值当结果
                        readState()
                        restartHint = hciOn == target && loaded
                        Log.i(TAG, "hci_log toggle -> want=$target read=$hciOn")
                    } else {
                        needGrant = true
                    }
                }
            },
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = ctx.getString(R.string.devtools_hci_log_desc),
            color = BrewDim,
            fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (restartHint) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = ctx.getString(R.string.devtools_hci_log_restart_hint),
                color = BrewSuccess,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        if (needGrant) {
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(BrewWarning.copy(alpha = 0.08f))
                    .padding(10.dp),
            ) {
                Text(
                    text = ctx.getString(R.string.devtools_hci_log_need_grant, ctx.packageName),
                    color = BrewWarning,
                    fontSize = 10.sp,
                )
                Spacer(modifier = Modifier.height(8.dp))
                // 深链兜底：无授权也能去系统开发者选项手动开关（不困在「点了没反应」）
                Text(
                    text = ctx.getString(R.string.devtools_hci_log_open_dev),
                    color = BrewTeal,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp))
                        .background(BrewTeal.copy(alpha = 0.1f))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .clickable {
                            LabHaptics.tap(ctx)
                            runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure { Log.w(TAG, "open dev options failed: ${it.message}") }
                        },
                )
            }
        }
    }
}
