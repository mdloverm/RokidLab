package com.rokidlab.rokidlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import java.io.File

/**
 * 眼镜端 WiFi 真实状态上报（2026-11-17 修「设置卡 WiFi 状态不真实」）。
 *
 * 背景：手机端设置卡此前显示的是「配过一次」的本地记录（markGlassesWifiConfigured），
 * 与眼镜此刻的真实连接毫无关联——配完掉线/漫游/根本没连上都照样显示「已连接」。
 * 配网/连接由官方 setting 模块处理（回执 `Wifi_Connect_Status` 只在配网时回一次），
 * 没有常驻查询通道 ⇒ 由本对象补上：眼镜端自己读系统 WiFi 状态，经既有 ASR 推送
 * 通道（MARKER_GLASSES_WIFI + JSON）主动上报。
 *
 * 触发时机（三路，全部汇到 [reportNow]）：
 *  1. 默认网络回调（注册即发一次初始态，之后每次变化都发）；
 *  2. 手机端 `rokidlab_wifi_query` 查询指令（设置卡出现时主动拉一次，force=true）；
 *  3. （无需链路就绪钩子：推送失败静默丢弃，下一次状态变化/查询会补上。）
 *
 * **双出口**（2026-11-17 补）：
 *  - 推送（AsrPushServer.pushControl）：实时，但只在推送客户端在线时送达——实测推送断开
 *    期间（RFCOMM busy / WiFi 直连未建）上报全部 NO_CLIENT 丢失，手机端设置卡永远回落
 *    到「已配置」旧记录，冒充实时状态；
 *  - **状态文件兜底**：同一份 JSON（含 ts）追加写入 `getExternalFilesDir(null)/
 *    glasses_wifi.json`，手机端设置卡查询时经 ADB `cat` 拉取（与 ai_asr.log 同款文件
 *    通道，不依赖推送长连接）。文件在状态变化 / force 查询时重写，手机端以 ts 判新旧。
 *
 * 权限现实（都不需要动态申请）：
 *  - ACCESS_NETWORK_STATE / ACCESS_WIFI_STATE 在 manifest（读连接状态与 connectionInfo）；
 *  - **SSID 需要「定位权限」**（Android 10+ 系统限制）：RokidLink 没有定位权限 ⇒
 *    connectionInfo.ssid 恒为 `<unknown ssid>`，此时上报 `ssidKnown:false`，
 *    手机端只显示「已连接 WiFi」不带名字——真实状态优先于完整信息，不猜不编。
 *
 * 节流：同一状态 30s 内不重推（网络回调可能连发），force=true（查询触发）跳过节流。
 */
internal object GlassesWifiReporter {

    private const val TAG = KeyButtonService.TAG

    /** 相同状态的重推节流窗（网络回调连发防抖） */
    private const val THROTTLE_MS = 30_000L

    /** WiFi 状态文件名（位于 getExternalFilesDir(null)，与 ai_asr.log 同目录） */
    private const val FILE_NAME = "glasses_wifi.json"

    @Volatile
    private var callbackRegistered = false

    @Volatile
    private var lastPushMs = 0L

    @Volatile
    private var lastJson: String? = null

    /** 状态文件里已落盘的 JSON（变化才重写文件，避免 onCapabilitiesChanged 高频重写） */
    @Volatile
    private var lastFileJson: String? = null

    /** 进程内注册一次默认网络回调；注册即触发一次初始状态上报 */
    fun start(service: Context) {
        if (callbackRegistered) return
        callbackRegistered = true
        try {
            val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    reportNow(service)
                }

                override fun onLost(network: Network) {
                    reportNow(service)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    // WiFi 连上/断开、能力变化（含 VPN 叠加导致 activeNetwork 换网）都会走到这里
                    reportNow(service)
                }
            })
            Log.i(TAG, "GlassesWifiReporter: network callback registered")
        } catch (e: Exception) {
            Log.w(TAG, "GlassesWifiReporter: register callback failed: ${e.message}")
            callbackRegistered = false
        }
    }

    /**
     * 读系统 WiFi 状态并上行。调用线程任意（读系统服务线程安全；推送内部有线程模型）。
     * @param force true = 跳过 30s 节流（查询指令触发，用户正在盯着设置卡看）
     */
    fun reportNow(service: Context, force: Boolean = false) {
        try {
            val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val connected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

            // SSID 尽力而为：没有定位权限时系统返回 "<unknown ssid>"，如实标 ssidKnown=false
            var ssid: String? = null
            if (connected) {
                val wm = service.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val raw = runCatching { wm.connectionInfo?.ssid }.getOrNull()
                val cleaned = raw?.removeSurrounding("\"")
                if (!cleaned.isNullOrBlank() &&
                    !cleaned.equals("<unknown ssid>", ignoreCase = true) &&
                    !cleaned.equals("0x", ignoreCase = true)
                ) {
                    ssid = cleaned
                }
            }
            val json = buildString {
                append("{\"connected\":").append(connected)
                append(",\"ssid\":")
                append(if (ssid != null) "\"$ssid\"" else "null")
                append(",\"ssidKnown\":").append(ssid != null)
                append("}")
            }
            val now = System.currentTimeMillis()
            // ── 出口 1：状态文件兜底（状态变化或 force 查询时重写；与推送节流独立）──
            // 手机端设置卡经 ADB cat 拉取本文件，不依赖推送长连接是否在线。
            // ts 放文件内容里，手机端用它判断「这份状态是多久前写的」。
            if (force || json != lastFileJson) {
                try {
                    val dir = service.getExternalFilesDir(null)
                    if (dir != null) {
                        val tmp = File(dir, FILE_NAME + ".tmp")
                        tmp.writeText("{\"ts\":$now," + json.removePrefix("{"))
                        val target = File(dir, FILE_NAME)
                        if (!tmp.renameTo(target)) {
                            // rename 失败（极端文件系统行为）直接落主文件，宁可非原子也不丢状态
                            target.writeText("{\"ts\":$now," + json.removePrefix("{"))
                            tmp.delete()
                        }
                        lastFileJson = json
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "wifi status file write failed: ${e.message}")
                }
            }
            // ── 出口 2：推送（实时优先；NO_CLIENT 丢失时由出口 1 兜底）──
            // 节流：与上次同内容且 30s 内 → 跳过（force 除外）
            if (!force && json == lastJson && now - lastPushMs < THROTTLE_MS) return
            lastJson = json
            lastPushMs = now
            val outcome = AsrPushServer.pushControlDetailed(LinkProtocol.MARKER_GLASSES_WIFI + json)
            Log.i(TAG, "wifi report: $json -> $outcome")
        } catch (e: Exception) {
            Log.w(TAG, "wifi report failed: ${e.message}")
        }
    }
}
