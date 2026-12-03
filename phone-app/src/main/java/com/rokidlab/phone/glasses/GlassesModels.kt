package com.rokidlab.phone.glasses

/**
 * 眼镜端连接状态快照（CxrLHiRokidSession 对外连接状态模型）。
 * 原定义于 CxrLHiRokidSession.kt 底部，纯机械外移至本文件，未做逻辑改动。
 */
data class CxrConnectionState(
    val authorized: Boolean = false,
    val cxrlConnected: Boolean = false,
    val glassBtConnected: Boolean = false,
    /**
     * 眼镜是否被佩戴（镜腿展开）。镜腿折叠时 SDK 报 false，此时链路虽未断，
     * 但眼镜已休眠、不可交互 —— 按断开处理。
     *
     * 默认 true：兼容不报佩戴状态的旧 SDK/眼镜端，避免误判成「一直断开」。
     */
    val wearing: Boolean = true,
) {
    val connected: Boolean
        get() = wearing && cxrlConnected && glassBtConnected

    val connecting: Boolean
        get() = wearing && authorized && (cxrlConnected || glassBtConnected) && !connected
}
