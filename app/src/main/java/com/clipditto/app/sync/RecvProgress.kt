package com.clipditto.app.sync

/** 文件共享接收进度状态（[RecvProgress.state] 取值） */
object RecvState {
    /** 正在接收：received/total 为当前进度 */
    const val RECEIVING = 0

    /** 已落盘入库 */
    const val DONE = 1

    /** 落盘失败 */
    const val FAILED = 2

    /** 对方取消发送 / 连接中断（文件不完整，已丢弃） */
    const val ABORTED = 3

    /** 本机拒收（body 已下载但未保存；不计入失败，仅用于移除界面行） */
    const val REJECTED = 4
}

/**
 * 文件共享一次接收的进度（由 LanSyncServer 在 HTTP 服务线程上回调，回调方不得阻塞）。
 * [sessionId] 唯一标识一次文件传输；同一 sessionId 的多帧就地更新界面行。
 */
data class RecvProgress(
    val sessionId: String,
    val fileName: String,
    val fromDeviceName: String,
    val received: Long,
    val total: Long,
    val state: Int
)
