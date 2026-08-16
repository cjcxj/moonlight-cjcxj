package com.limelight.sideband

/**
 * 旁路通道指令分发器接口
 *
 * 实现此接口的对象会收到 PC 端发来的所有控制指令（CmdID != 2 的包）。
 * 由 [com.limelight.CursorServiceManager] 在解析协议时调用。
 *
 * 协议格式（PC → Android 控制指令包）：
 *   [BodyLen(4)] [MAGIC_HASH(4)=0xFFFFFFFF] [CmdID(4)] [ReqID(4)] [PayloadLen(4)]  [Payload.../]
 *
 * 老的文本光标状态包（CmdID=2）走固定 20 字节格式，由 CursorServiceManager 内部处理，
 * 不会经过这里。
 */
interface SidebandCommandDispatcher {

    /**
     * 处理 PC 端发来的控制指令
     *
     * @param cmdId     指令 ID（参见 [SidebandCmd]）
     * @param reqId     请求 ID（用于匹配请求/响应；PC 主动推送时为 0）
     * @param payload   负载数据（可能是空数组）
     */
    fun onCommand(cmdId: Int, reqId: Int, payload: ByteArray)
}
