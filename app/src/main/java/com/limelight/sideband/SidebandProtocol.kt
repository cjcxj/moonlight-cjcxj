package com.limelight.sideband

/**
 * 旁路通道指令 ID 常量
 *
 * 与 D:\SRC\cpp\moonlight-sideband\include\SidebandProtocol.hpp 中的命名空间保持一致。
 */
object SidebandCmd {
    // === 通用 ===
    const val HEARTBEAT = 1
    const val TEXT_CURSOR_STATE = 2   // 老格式，CursorServiceManager 内部处理
    const val HELLO = 3

    // === 认证（分级授权）===
    // 光标推送与只读查询（10/14）不需要认证，因此不填令牌时这些功能照常可用。
    // 只有会改变系统状态的指令（12/16/17）要求该连接先提交令牌。
    // 令牌来自 PC 端 moonlight_sideband.ini，托盘右键「打开配置文件」可见。
    const val AUTH_REQ = 4    // Android -> PC, payload: {"token":"..."}
    const val AUTH_RESP = 5   // PC -> Android, payload: {"ok":true} / {"ok":false,"error":"..."}

    // === Display 控制 ===
    const val DISPLAY_LIST_REQ = 10
    const val DISPLAY_LIST_RESP = 11
    const val DISPLAY_SWITCH = 12
    const val DISPLAY_CURRENT = 13

    // === Display 模式 / 缩放修改 ===
    const val DISPLAY_MODE_LIST_REQ = 14
    const val DISPLAY_MODE_LIST_RESP = 15
    const val DISPLAY_MODE_SET = 16
    const val DISPLAY_SCALE_SET = 17

    // === Audio 输出控制（对应 PC 上 Windows 声音设置的"选择播放声音的位置"）===
    // 30 是只读查询；32/33/34 会改系统状态，要求该连接先提交令牌。
    const val AUDIO_LIST_REQ = 30      // Android -> PC, payload: 空
    const val AUDIO_LIST_RESP = 31     // PC -> Android, payload: {"devices":[{id,name,volume,muted,is_default,...}]}
    const val AUDIO_DEFAULT_SET = 32   // Android -> PC, payload: {"device_id":"..."}      [需认证]
    const val AUDIO_VOLUME_SET = 33    // Android -> PC, payload: {"device_id":"...","volume":0-100}  [需认证]
    const val AUDIO_MUTE_SET = 34      // Android -> PC, payload: {"device_id":"...","muted":true}    [需认证]
    const val AUDIO_OP_RESP = 35       // PC -> Android, 上面三条写指令的统一响应 {"ok":bool,...}
    const val AUDIO_STATE = 36         // PC -> Android, 状态变化主动推送，payload 同 AUDIO_LIST_RESP

    // === Sunshine 配置（阶段 3）===
    const val SUNSHINE_CONFIG_READ = 20
    const val SUNSHINE_CONFIG_RESP = 21
    const val SUNSHINE_CONFIG_WRITE = 22
    const val SUNSHINE_RESTART = 23
    const val SUNSHINE_STATUS = 24

    // === 用户扩展区 ===
    const val USER_RESERVED_START = 100
    // PC -> Android，扩展文本光标推送（需 HELLO 声明 caret_ext）
    const val TEXT_CURSOR_EXT = 102
    // PC -> Android，鼠标模式建议（需 HELLO 声明 mouse_mode）
    // payload: {"mode":"absolute"|"relative","reason":"desktop"|"fullscreen"|"cursor_hidden"|"cursor_clipped"}
    const val MOUSE_MODE_HINT = 103
}

/**
 * 旁路通道协议常量
 */
object SidebandProtocol {
    /** 标记控制指令包的特殊 Hash 值 */
    const val MAGIC_HASH: Int = -1  // 0xFFFFFFFF as signed int

    /** 控制指令包头大小（BodyLen 之后）：Hash + CmdID + ReqID + PayloadLen */
    const val COMMAND_HEADER_SIZE = 16

    /** 光标包头大小（BodyLen 之后）：Hash + HotX + HotY + Frames + Delay */
    const val CURSOR_HEADER_SIZE = 20

    /** 默认端口（与 PC 端 moonlight-sideband 一致） */
    const val DEFAULT_PORT = 5005
}
