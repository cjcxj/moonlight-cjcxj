# Crown 串流与网络快照测试

此目录是可选集成测试，仅在指定 Gradle 初始化脚本时挂接到 `com.limelight.crown_host_test`。需要 Android 11 x86_64 模拟器 `emulator-5574`、Windows Sunshine、`adb` 和 Python 3.11（安装 `psutil`）。请使用独立测试模拟器和空白测试包数据。

从仓库根目录执行以下命令。`--sunshine` 指向包含 `sunshine.exe` 和 `assets` 的目录。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/crown-host/Build-Lab.ps1
python -B tools/crown-host/lab.py --sunshine D:/Apps/Sunshine --fresh --direct
```

`--fresh` 仅清空模拟器上 `com.limelight.crown_host_test` 的数据，避免之前的默认配置或同步记录干扰空库断言。加 `--mode stream` 或 `--mode sync` 可单独执行其中一组。脚本在本机回环地址临时监听 49732，使用 `adb reverse` 连接模拟器上的测试目录与检查点。串流经模拟器网关 `10.0.2.2` 访问另一组测试端口，以 49389 为基准。使用临时复制的 Sunshine 可执行文件和资源、单独的主机身份，以及测试应用新生成的客户端公钥证书。测试程序只关闭自己启动的子进程。临时服务与反向映射在结束时释放。

`--direct` 直连隔离主机。省略时通过 127.0.0.1 向 127.0.0.2 转发 TCP 数据和 UDP 数据报，供可控断网使用。两种方式都使用加密 RTSP，均无额外的 TCP 关闭延迟。

在这台模拟器上，网关有时将响应最后一个字节标为 TCP 紧急数据。Android 的加密 RTSP 套接字已启用 `SO_OOBINLINE`，长度及认证检查继续生效。可用 `python -B tools/crown-host/tcp_probe.py` 复测，需要 `ANDROID_HOME` 和 NDK 28.2.13676358。该测试在回环端口 49756 发送已知字节序列，分别用默认设置与内联设置测试 52、155、368 字节响应。输出的元组表示实际收到的普通字节数和带外字节值，-1 表示未检测到紧急标记，0 表示检测到标记但没有独立读出带外字节。每组 500 次，内联组必须逐字节匹配。

## 串流检查

使用当前 Windows 桌面的实时视频流，测试期间请勿在桌面显示敏感内容。主机禁用键盘、鼠标和手柄的系统注入，读取 Sunshine 解密后、交给操作系统前的键盘包日志。每次转移保留原始包数，连续同向重发合并为一次状态变化。

1. 两个 Android 指针各按一个映射到 A 的按钮。松开第一个指针后，主机应无新增包。最后一个指针松开时才应收到 A 的释放。
2. 按住持续宏并确认主机收到 W 按下。此时直接结束隔离主机进程，原会话已无法接收抬起包。客户端需自行检测连接终止、取消等待、清空按压状态。
3. 使用相同主机身份和配置重新打开 Game。经过原宏的 30 秒等待期限，验证新会话没有迟到的 Q 或其它旧按键，再分别按下和松开 A 与持续宏，检查新会话中的 W 释放。

## 保持主机运行的断网检查

```powershell
python -B tools/crown-host/lab.py --sunshine D:/Apps/Sunshine --mode stream --fresh --network-cut
```

在第二步中同时按住持续宏和两枚 A，核实 A 有两个来源、W 有一个来源。屏蔽串流网络，保留独立的检查通道。客户端断线且按压、来源、活跃键和宏全部清空，主机记录 `Resetting Input...` 与 `Session ended`，并确认视频及控制数据报均有丢弃后，才恢复网络。检查同一个 Sunshine 子进程仍在运行，重新启动 Game 并重复第三步。

### 运行中主机的按键状态

```powershell
python -B tools/crown-host/lab.py --sunshine D:/Apps/Sunshine --mode stream --fresh --network-cut --memory-host .\Sunshine-Crown-Repeat.exe
```

`--sunshine` 提供 `assets` 和 `zlib1.dll`。`--memory-host` 指向用 [sunshine-memory.patch](sunshine-memory.patch) 编译的独立测试程序。脚本核对可执行文件中的测试标记、启动日志、临时主机 UUID 以及贯穿两次会话的子进程 PID。原版 Sunshine 不能用于该参数。构建说明见 [MEMORY-HOST.md](MEMORY-HOST.md)。

V2 测试主机开启键盘处理，使用 Sunshine 默认延迟 500 毫秒和频率 24.9 Hz。脚本检查启动日志确认两项配置。测试版不创建 Windows 键盘设备，将最终输出送入内存记录器。旧版关闭连发的实验仍可用 `Crown-memory-host-tests.zip` 中配套的脚本和程序复测。

1. 客户端 50、75 毫秒的重发经 Sunshine 去重。只有 `repeat_key()` 调用期间对已按住的同一按键再次发出的按下才记作 `CROWN_REPEAT`。三指按下时先 W 后 A。Sunshine 只为最近按下的 A 保留定时任务。必须在 A、W 同时按住后看到至少两次 A 连发，才切断网络。
2. 从断网到主机判定断线期间，应继续看到连发。`CROWN_CANCEL removed=1` 表示 `input::reset()` 实际从任务队列移除了定时任务。真实输入队列执行 `reset_input_state()` 时，分别在 `reset_keyboard_keys()` 前后遍历 `key_press`，统计 `pressed` 为真的条目。`pressed=0` 表示没有按住的键，已释放的缓存条目可以保留。独立记录器的按住数 `sink` 和 `pressed` 必须从 2 变成 0。重置区间只能出现 A 和 W 各一次释放，允许顺序互换。检查通过后才恢复网络。
3. 在断网后第 31 秒核对完整事件历史。重置结束到重新操作之间不能出现任何键盘事件，包括旧定时回调发现按键已松开而退出的 `CROWN_IDLE`。重新短按 A、W 后只允许 `A+ A- W+ W-` 和新 W 定时器的 `CROWN_IDLE 87`。任何额外抬起均判失败。

将上面命令的标准输出保存为 UTF-8 文本后，可用 `python -B tools/crown-host/check_repeat_log.py repeat-host.log` 检查记录，并在其副本上模拟取消失败、重复释放、残留回调等十种故障。该命令仅复核已完成的实验。

### 独立源码回放

原版 Sunshine 禁用键盘时跳过内部键表。可用 Zig 0.14.1 和 Sunshine 源码（本次为 `dfa9e884`）在 Windows 单独编译键盘处理与重置函数。以下命令从源码提取完整函数，使用内存记录器替代系统键盘，禁用自动重发，任务队列同步执行。这里只支持无修饰键的 A、W、Q。在实际断网日志中按顺序取出按键包及会话重置标记，再送到该程序，核对重置时 A 和 W 各释放一次、键表归零、重连后重新按下有效。此项验证源码行为，未读取运行中 Sunshine 的内部键表或 Windows 系统键态。

```powershell
python -B tools/crown-host/keyboard_probe.py D:/SRC/cpp/Sunshine app/build/outputs/crown-host/keyboard-probe.exe
python -B tools/crown-host/lab.py --sunshine D:/Apps/Sunshine --mode stream --fresh --network-cut --keyboard-probe app/build/outputs/crown-host/keyboard-probe.exe
```

## 同步检查

应用自带的 `ConfigurationSyncManager` 通过 Android 文档目录备份。测试专用的非导出提供器把该目录连接到主机内存中的 HTTP 文件服务。服务拒绝非空明文快照，记录上传和下载的密文字节数与摘要。客户端验证密码、删除本次创建的源配置，导入读回的快照并再次导入。检查持续宏、常规绑定、未知扩展字段和跨配置跳转目标。测试范围为同设备在线目录往返，不涉及第三方云盘或另一个设备的身份迁移。
