package com.rokidlab.protocol

import java.util.UUID

/**
 * 传输层常量（双端唯一真值）。
 *
 * 放在纯 JVM 的 `:protocol` 模块里，手机端与眼镜端引用同一份，避免 UUID / 端口
 * 在两端各写一份后漂移（历史上 `AiChannel` / `LinkProtocol` 已因此吃过亏）。
 */
object LinkTransport {
    /**
     * 既有蓝牙 SPP 隧道 UUID（标准串口 profile）。
     *
     * 5556(adbd) / 7660(ASR 推送) / 7654(投屏) / 7658(.aix) / 8849(WebServer)
     * 全部复用这一个 SCN。保持历史兼容，**不要改这个 UUID**。
     */
    val TUNNEL_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    /**
     * LabLink 专用 RFCOMM UUID（独立 SCN）。
     *
     * 🚨 为什么必须独立：Android 蓝牙栈对「同一对设备 + 同一 SCN」只允许一条
     * 客户端通道同时存在。既有隧道都是短连接，靠 `openRfcomm()` 的短退避重试
     * 可以互相错开；但 LabLink 是**常驻长连接**，任何一条旧通道新建 RFCOMM 时
     * 都会命中 `RFCOMM_CreateConnectionWithSecurity: already at opened state`，
     * 并连带把 LabLink 正在用的那条 CLOSE 掉（真机 2026-11-06 实测
     * `Client connected on :5556` → 1ms 后 `transport half-open (reader): EOF`）。
     *
     * 独立 UUID ⇒ 独立 SDP 服务记录 ⇒ 独立 SCN / DLCI，物理上不再争抢。
     * 线格式不变：手机端仍先发 4 字节目标端口，眼镜端复用同一个
     * `BtTunnelServer.handleConnection()`。
     */
    val LABLINK_UUID: UUID = UUID.fromString("6f2a9c14-8d3b-4e71-9a05-3c7e1b6d24f8")

    /** 眼镜端 LabLinkServer 的 TCP 监听端口 */
    const val LABLINK_PORT = 7700

    /** 手机侧 LabLink 隧道的本地 TCP 端口（= 5556 + 7700 - 5555，与既有分配规则一致） */
    const val LABLINK_LOCAL_PORT = 7701
}
