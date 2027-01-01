# PHASE 3 + PHASE 4 + 24 小时唤醒加固

状态：核心代码、单元测试和可安装 debug APK 已完成；未在 OPPO Reno14 F 5G 真机验证（PHASE 5 的真机长测仍需在手机上执行）。正式签名的 release APK 需要仓库 secrets（`KEYSTORE_*`、`RELEASE_SIGNER_SHA256`），当前环境没有这些 secrets，因此本轮提供的是 debug 签名的可安装 APK。

## 1. 24 小时唤醒（真实本地 KWS）

`android-oppo` 壳里的空引擎 `UnavailableWakeWordEngine` / `JarvisWakeWordService` 已删除，不需要再接入：主 `app` 的 `JarvisService`（`foregroundServiceType="microphone"`）本来就用 `VoiceInput` 里的真实 Sherpa-ONNX `KeywordSpotter` 监听 `WakeModel.KEYWORDS`（`@JARVIS` 和 `@HEY_JARVIS`）。本次补齐 24 小时运行所需的环节：

- **低误唤醒**：新增 `WakeGate`（1500 ms 冷却），同一次“Jarvis”或紧邻的重复触发只唤醒一次；已有模型阈值和“Jarvis 说话时不听自己”的逻辑保持不变。`WakeGateTest` 覆盖冷却、reset 和时钟回退。
- **开机自启**：`BootReceiver` 处理 `BOOT_COMPLETED`、`QUICKBOOT_POWERON` 和 `MY_PACKAGE_REPLACED`。需要用户保持 Jarvis 开启（引导完成时会打开 `startOnBoot`），并在引导里给足权限；Android 14+ 允许有“显示在其他应用上层”权限的应用从后台启动麦克风前台服务。
- **被杀/划掉恢复**：`JarvisService` 保持 `START_STICKY`；`onTaskRemoved` 和意外 `onDestroy` 时若仍处于开启状态，`KeepAlive` 用非精确 AlarmManager 广播（`RestartReceiver`，无需额外闹钟权限）在 1.5–2 秒后重新启动；用户“Turn off”或通知栏关闭后不再重启。无障碍服务连接时也会重试启动。
- **说明**：ColorOS 可能仍会杀掉后台应用；开机/恢复能否成功还取决于用户在 ColorOS 自启动、后台高耗电、多任务加锁和电池不优化里的设置。这些无法由代码保证，也不能在这里用真机验证。

## 2. PHASE 3：满血离线大模型（可切换大小）

`RuntimeConfig.MODELS` 提供三档免费的 Qwen2.5-Instruct Q4_K_M GGUF，设置页“Assistant”卡片可选择，`EmbeddedRuntime` 按所选档位下载、校验和启动：

| 档位 | 文件 | 真实字节数（2027-01-01 Hugging Face 响应头核对） | 大小 |
|---|---|---|---|
| `1.5b`（默认） | `qwen2.5-1.5b-instruct-q4_k_m.gguf` | 1,117,320,736 | 1.04 GiB |
| `3b` | `qwen2.5-3b-instruct-q4_k_m.gguf` | 2,104,932,768 | 1.96 GiB |
| `7b` | `qwen2.5-7b-instruct-q4_k_m.gguf`（bartowski 单文件） | 4,683,074,240 | 4.36 GiB |

- 继续用应用内 llama.cpp（`libllama_server.so` 私有 Unix socket），不引入 Ollama 或付费 Key。
- 全设备约 12 GB 内存，7B 加载后内存占用高；默认仍是 1.5B，7B 作为用户主动选择的满血档，若被 ColorOS 杀掉或加载失败会回退/报告，不假装成功。
- 切换档位会停止正在运行的本地服务；不自动删除旧档模型文件。设备存储不足时下载器会明确报错。

## 3. PHASE 4：中文快捷指令（不经过大模型）

新增 `ChineseFastCommands`，在 `FastCommandRouter` 里处理完整的中文短句，毫秒级执行；未命中或带“然后/并且/顺便”等两步句直接返回 null，交给本地/云端模型，避免截断自然语言：

- 打开应用/设置页（微信、QQ 音乐、打开设置、打开无线网设置、关闭蓝牙等）
- 系统控制：返回/桌面/最近任务/通知栏/快捷设置、截屏、锁屏、滚动
- 音量（静音/取消静音/调大/调小/调到 N）、手电筒（开/关/切换）、媒体（播放/暂停/下一首/上一首）
- 查询（时间/日期/电量）、计时器和闹钟（数字时长、上午/下午/晚上钟点）
- 拨号、联系人电话（危险操作仍走现有确认/敏感按钮保护）、点击文字、输入文字
- 搜索、YouTube 搜索/播放
- 模式切换、下载离线模型、离线模型状态
- 保持原有“中文模式/说中文”切换

测试见 `app/src/test/java/com/jarvis/assistant/router/ChineseFastCommandTest.kt`。

## 4. 下载体积（真实大小核算）

Android 安装包和模型都从网络下载到手机。**只有三档 GGUF 的字节数来自 Hugging Face HTTP 响应头核对**；ASR、唤醒、Kokoro 和 APK 的大小全部是估算，来自应用内标注或构建产物，没有做真实下载/安装实测：

| 组件 | 估算大小 | 来源 |
|---|---|---|
| APK（arm64 debug，构建产物约 29 MB） | 约 0.03 GiB（估算） | 构建产物估算 |
| 唤醒模型 KWS（只保留 int8，压缩包约 17 MB） | 约 0.005 GiB（估算） | 应用内标注估算 |
| 英文离线识别 Kroko | 约 0.057 GB（估算） | 应用内标注估算 |
| 中文离线识别 bilingual int8 | 约 0.19 GB（估算） | 应用内标注估算 |
| Kokoro 英文语音（int8 压缩包标注约 103,248,205 B） | 约 0.10 GiB（估算） | 应用内标注估算 |
| 离线大模型 1.5B / 3B / 7B | 1.04 / 1.96 / 4.36 GiB | 响应头核对的精确字节数 |
| 中文回复语音 | 用系统中文 TTS，不额外下载模型 | — |

- 默认（1.5B）：约 **1.45 GiB**（估算合计）
- 选 3B：约 **2.37 GiB**（估算合计）
- 选 7B：约 **4.77 GiB**（估算合计，在用户目标 3–8.5 GB 内；按十进制约 5.1 GB）
- 若三档模型全部保留：再加 1.5B 和 3B 约 3.0 GiB，总计约 7.8 GiB（估算合计），仍在目标内。
- 注意：合计值除三档 GGUF 字节外均为估算，实际随版本和设备略有浮动；未把模型自带示例音频、fp32 文件或未下载的 TTS 模型算进去。

## 5. 测试与未验证

- 单元测试：`ChineseFastCommandTest`、`WakeGateTest`、`RuntimeConfigTest`（新增档位检查）以及完整 `testDebugUnitTest`。
- PHASE 5 APK 产物：`app/build/outputs/apk/debug/` 下的四个 debug APK（`app-arm64-v8a-debug.apk`、`app-armeabi-v7a-debug.apk`、`app-x86_64-debug.apk`、`app-universal-debug.apk`），通过 `python3 scripts/check-apk-abis.py debug` 检查 ABI；本轮回复中提供可下载链接。
- 未验证（需真机）：锁屏/息屏 24 小时唤醒率与耗电、ColorOS 杀进程后的恢复、开机自启、7B 在 12 GB 内存上的加载速度/稳定性/发热、中文快捷指令在真实中文语音识别文本上的命中率、下载速度和真实 APK 安装。
