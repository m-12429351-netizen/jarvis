# Jarvis-Live 整合可行性审查（Android 原生 JARVIS / OPPO Reno14 F 5G）

审查日期：2027-01-01。审查对象：

- Android 原生：`m-12429351-netizen/jarvis` 分支 `jaycus/reno14f-mobile`
- Web/桌面：`samukbg/Jarvis-Live` 分支 `main`

## 1. 两个项目的真实架构

### Android 原生 JARVIS（本仓库）

- Kotlin 原生应用，`compileSdk/targetSdk 35`，`minSdk 26`，前台服务 `JarvisService`
  （`foregroundServiceType="microphone"`）+ 无障碍服务执行手机操作，另有悬浮球、灵动岛。
- 语音运行时为 sherpa-onnx 1.13.8 AAR（构建时自动下载并校验 SHA-256）：
  - 唤醒：`WakeModel` GigaSpeech KWS 流式模型，关键词 “Hey Jarvis” / “Jarvis”，
    在前台服务中持续监听麦克风。这是 Android 原生后台监听，不是浏览器页面监听。
  - 英文识别：`SpeechModel` Kroko 流式 Zipformer（约 57 MB 下载），完全离线。
  - 中文识别（审查前）：走 Android/Google `SpeechRecognizer` 的 `zh-CN`，可能联网；
    离线模式下不可用。`useOfflineAsr` 仅对 `speechLanguage == "en"` 为真。
  - 英文朗读：Kokoro 离线 TTS（约 100 MB）；中文回复走系统中文 TTS，不冒充离线中文语音。
- 本地 LLM：已有完整的 Android 本地推理方案，并非 Ollama：
  `EmbeddedRuntime` 在应用私有目录内以 Unix socket 方式运行 llama.cpp 的
  `llama-server`（`scripts/build-llama-android.sh` 按 ABI 构建 `libllama_server.so`），
  模型为 Qwen2.5-1.5B-Instruct Q4_K_M GGUF（约 1.12 GB，Apache-2.0），从 Hugging Face
  免费下载，无需 API Key。另支持 LM Studio/Ollama 局域网服务、Termux 内 llama-server、
  以及需要密钥的云端模型（可选，本整合不引入任何必须付费的服务）。

### Jarvis-Live（samukbg/Jarvis-Live）

- 独立的 React 19 + Vite + Node.js 桌面/Web 项目（MIT，Copyright Samuel Gomes）。
- 唤醒：浏览器内运行。页面打开时麦克风经 Web Audio 切分短音频片段，
  用 `@huggingface/transformers` 在浏览器 Worker 里加载
  `onnx-community/moonshine-tiny-ONNX`（固定 revision `a6da1241…`）做短片段转写，
  再用正则匹配 “Jarvis”。依赖浏览器页面存活、麦克风权限与前台标签页状态。
- 该项目的手机 App 是连接桌面服务器的客户端，不是在手机上独立运行的唤醒服务。

## 2. Moonshine 结论（按要求逐项核实）

1. **语言**：`moonshine-tiny` 是 UsefulSensors 的英文 Tiny 模型（约 27M 参数，
   英文语音识别）。它不支持中文。把它的转写结果当作中文识别是错误的，本整合不采用。
2. **形态**：Jarvis-Live 使用的是浏览器 WASM（ONNX Runtime Web）+ Web Worker，
   模型从 Hugging Face 下载后缓存在浏览器中。它不是 Android 原生后台服务，
   页面关闭、锁屏切后台或浏览器被系统回收后就不再监听。
3. **能否适配 Android**：技术上可把同一 ONNX 模型搬到 Android 用 sherpa-onnx/ONNX
   Runtime 运行，但没有必要：Android 端已有同为流式 Zipformer 的 KWS 唤醒模型，
   体积更小、专为关键词检测设计，并已在前台服务中验证。Moonshine 是通用转写模型，
   用它做唤醒要额外加 VAD 与分段逻辑，延迟和误唤醒风险都更高。
4. **因此**：保留 Android 端原生 KWS 唤醒（“Jarvis”），不复制 Jarvis-Live 的
   浏览器唤醒实现，也不宣称浏览器唤醒等于 Android 锁屏后台唤醒。
   Android 锁屏后台唤醒的真实条件是：前台服务存活 + 麦克风前台服务类型 +
   ColorOS 电池/自启白名单设置。本整合只保证代码路径正确，真机锁屏效果需实测。

## 3. Ollama 结论

Ollama 官方仅提供 macOS、Windows、Linux 桌面/服务器构建，没有 Android 原生 App
或 Android 可嵌入运行时。在手机上跑 Ollama 只能用 Termux 编译版，属于非官方路径，
稳定性和耗电都不可控。Android 端已有更合适的方案：应用内 llama.cpp server
（见第 1 节），同一 GGUF 模型、无需服务器进程外置、无需付费 Key。
本整合不引入 Ollama 到手机端，仅保留已有的局域网 Ollama 连接能力（连电脑上的服务）。

## 4. 中文能力选型（全部免费、无需付费 Key）

| 环节 | 选型 | 说明 |
|---|---|---|
| 唤醒 | 现有 GigaSpeech KWS “Hey Jarvis/Jarvis” | 英文唤醒词，用户说 “Jarvis” 即可；不冒充中文唤醒模型 |
| 中文识别 | sherpa-onnx `streaming-zipformer-zh-int8-2025-06-30` | 真正的普通话流式模型，int8，安装后约 160 MB，与现有英文识别同一 `OnlineRecognizer` 接口；SHA-256 已核实 `5a283204…fd0` |
| 本地 LLM | 现有 Qwen2.5-1.5B-Instruct Q4_K_M + llama.cpp | 中文理解与回复；已有下载、校验、空闲释放与崩溃重启策略 |
| 中文朗读 | 系统中文 TTS（`zh-CN`） | 复用现有中文回复路径；无中文语音时明确报错，不用英文语音读中文 |
| 手机操作 | 现有无障碍服务 + 快捷命令/模型规划 | 保留全部现有功能 |

不选 SenseVoice/Paraformer 的原因：非流式或体积过大，需要额外 VAD 与整句等待，
与现有流式管线不匹配。备选双语 Zipformer（约 488 MB 下载）留作后续混说增强，
本次最小整合先用体积可控、已校验哈希的纯中文 int8 模型。

## 5. 许可证

- Android 本仓库：GPL-3.0。Jarvis-Live：MIT。本整合只复用其“短片段转写后匹配唤醒词”
  的思路与文案级逻辑，不复制 React/Node 代码；如后续引入其代码片段，必须保留 MIT
  版权声明并注意 GPL-3.0 的 copyleft 要求（MIT 代码并入 GPL 项目可再分发，但需保留声明）。
- sherpa-onnx：Apache-2.0。中文模型训练集 WenetSpeech 为 CC BY 4.0 且下载条款标注
  非商业用途；个人自用没有问题，商用分发前需另行核查模型卡。
- Qwen2.5-1.5B-Instruct：Apache-2.0。

## 6. 本次最小整合范围（已实施）

1. 新增 `SpeechModelZh`（普通话流式 int8 模型定义、下载、按文件过滤解包）。
2. `VoiceInput.load()` 按当前语言只加载一个识别器（英文 Kroko 或中文 Zipformer），
   切换语言时释放旧识别器，避免双模型常驻内存。
3. 中文文本处理：唤醒词残留（“贾维斯”等近音）、中文停止词、未说完判断
   （“然后/还有/和”等）、中文打断检测。
4. `JarvisService` 路由：中文且离线模型已安装 → 离线识别；未安装且在线/自动 →
   明确提示用在线识别；未安装且离线模式 → 明确报错，绝不悄悄联网或退回英文冒充。
5. 设置页：中文模式显示离线模型状态与下载入口；中英文字符串补齐。
6. 新增单元测试与真实引擎测试（Linux sherpa-onnx + 真实中文模型音频）。

## 7. 验收对应关系

说 “Jarvis” → 原生 KWS 唤醒 → 中文离线识别（或明确标注的在线识别）→
本地 Qwen 理解 → 现有授权手机操作 → 系统中文 TTS 回复。
真机语音效果（识别率、锁屏唤醒、耗电）必须在 OPPO Reno14 F 5G 上实测；
本报告只对代码路径与桌面真实引擎测试负责，不冒充真机结果。
