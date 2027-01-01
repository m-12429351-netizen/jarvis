# PHASE 2 方案：离线中文语音识别（zh-CN）

状态：核心代码已完成（未在真机上验证）。本文写清模型选择、运行时改动、离线/在线状态规则、测试和验收标准。

已实现：`SpeechModelZh`（bilingual zh-en int8 模型，约 190 MB）、`ModelDownloader.downloadSpeechZh`（解包时只保留 int8 文件，跳过 fp32 和示例音频）、按语言加载/切换识别器（只保留一个识别器在内存）、`useOfflineAsr` 按语言路由、设置页中文离线模型下载按钮与状态提示、离线模式缺模型时的明确错误、中文唤醒词残留清理和中文停止词。中文模式下的说话打断（barge-in）暂时关闭，等中文回声检测单独调参后再开启；识别准确率、下载速度和真实中文语音测试仍需 OPPO Reno14 F 5G 真机验证。

目标：在手机上完全离线识别用户说的普通话命令，唤醒词仍是 “Jarvis”，识别后走现有流程（快捷命令或本地/云端模型），回复用系统中中文 TTS。免费、开源、无强制付费密钥；不把在线识别伪装成离线；离线模式下不偷偷联网，也不偷偷退回英文。

## 1. 现状（起点）

- 运行时：`sherpa-onnx` 1.13.8（`app/build.gradle.kts` 自动下载 AAR）。
- 唤醒词：`VoiceInput.kt` 中 `WakeModel`，离线 KWS，英文 “Hey Jarvis” / “Jarvis”。
- 英文命令识别：`SpeechModel`，离线流式模型 Kroko，`OnlineRecognizer`（transducer：encoder / decoder / joiner / tokens.txt），约 57 MB。
- 中文命令识别（现在）：走 Android / Google `SpeechRecognizer`（`zh-CN`），可能需要联网；没有中文离线模型。
- `JarvisService.useOfflineAsr` 只在 `speechLanguage == "en"` 时为真，所以中文模式不用离线识别。
- 手机：OPPO Reno14 F 5G（CPH2743），8 GB 或 12 GB 内存，Snapdragon 6 Gen 1，256 GB 存储，ColorOS 15+（用户手机为 ColorOS 17）。内存和存储可以跑 200 MB 左右的流式 ASR 模型；但不要同时常驻英文和中文模型，也不要在本地大模型（Qwen 1.5B 约 1 GB）运行时再长期保留两个识别器。

## 2. 模型选择（已查证的信息）

### 首选：`sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`

| 项目 | 内容 |
|---|---|
| 语言 | 中文 + 英文混合（适合“打开 YouTube”“给妈妈打电话”这类中英混说） |
| 类型 | 流式 transducer（`OnlineRecognizer`），和现有英文识别接口完全一样 |
| 下载地址 | https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2 |
| 压缩包大小 | 约 488 MB（含 fp32 和 int8 两套文件） |
| 保留文件（int8） | `encoder-epoch-99-avg-1.int8.onnx` 约 174–182 MB，`decoder-epoch-99-avg-1.int8.onnx` 约 13 MB，`joiner-epoch-99-avg-1.int8.onnx` 约 3.1 MB，`tokens.txt`；安装后约 190–200 MB |
| 许可 | sherpa-onnx 代码为 Apache-2.0。模型来自社区（`csukuangfj/k2fsa-zipformer-chinese-english-mixed`），第三方目录把它标为 Apache-2.0；官方文档说明它由社区贡献、用内部数据集训练。商用再分发前要再看模型卡。个人使用没问题 |
| 运行时改动 | 不需要改 sherpa-onnx 版本，不需要 VAD |
| 实测数据 | 还没有。手机上速度和准确率要真机测试后才算数 |

### 备选 A：`sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30`

- 地址：https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30.tar.bz2
- SHA-256：`5a2832047ea1f97dd0dc595b816c230c4bafad65cfc0341fa57517cadc50afd0`
- 压缩包约 126 MB（132,634,597 字节）；文件：`encoder.int8.onnx` 约 154 MB，`decoder.onnx` 约 4.9 MB，`joiner.int8.onnx` 约 1.0 MB，`tokens.txt` 约 20 KB；安装后约 160 MB。
- 纯中文流式，较新，中文准确率应更好；中英混说弱一些。
- 许可提醒：icefall 代码 Apache-2.0，但训练集 WenetSpeech 是 CC BY 4.0 且下载条款写非商业用途。个人使用没问题；商用要谨慎。

### 备选 B（低内存/小下载）：`sherpa-onnx-streaming-zipformer-small-bilingual-zh-en-2023-02-16`

- 同一发布页；int8 encoder 约 41 MB（固定 batch），整套保留文件约 60 MB。准确率低于首选。只在首选太大或手机内存吃紧时用。

### 不选

- SenseVoice（int8 约 239 MB）：非流式，要加 VAD 和整句等待，延迟 2–4 秒，改动大。
- Paraformer bilingual（int8 约 237 MB）：更大，许可来源不如上面清晰。

## 3. 实现步骤

1. **模型定义**：在 `voice/VoiceInput.kt` 增加 `SpeechModelZh`（URL、`KEEP_FILES`、`dir = filesDir/asr_zh`、`isInstalled()`）。英文 `SpeechModel`、`WakeModel` 不改。
2. **下载与安装**：`ModelDownloader.downloadSpeechZh()`，复用 tar.bz2 解包，但解包时只保留 `KEEP_FILES`（跳过 fp32 文件），避免先解出 1 GB 再删除。下载前检查剩余存储（至少 700 MB），不够就给出明确错误。下载后可增加 SHA-256 校验（64 位哈希需在首次下载后固定）。安装入口放在设置页中文语音项及引导页（可选）。
3. **按语言加载识别器**：`VoiceInput.load()` 改为按当前 `speechLanguage` 加载：`en` 用 Kroko，`zh` 用 `SpeechModelZh`。切换语言时释放另一个识别器，避免两个模型同时常驻内存。两个模型都是 `OnlineRecognizer`，`CommandSession`、`partialText`、端点检测（`EndpointRule`）和 `MAX_COMMAND_MS` 可复用。
4. **中文文本处理**：现有 `VoiceInput` 的 `words()`、`clean()`、`endsMidSentence()`、`isBargeIn()`、`STOP_WORDS` 是按英文空格分词写的。必须补中文逻辑：
   - 唤醒词残留：中文识别可能输出“贾维斯”“佳维斯”等，要按拼音/近音从开头去掉；“Jarvis”英文残留继续支持。
   - 打断检测：中文没有空格，`words()` 会把整句当成一个词，“停止/别说了/取消”等打断词要单独匹配。
   - 停止词和未说完判断（“然后”“还有”“和”）要加中文版本。
5. **服务路由**：`JarvisService.useOfflineAsr` 改为“当前语言的离线模型已安装并可用”：`en` 看 Kroko，`zh` 看 `SpeechModelZh`。中文离线可用时，聆听、部分文本显示、回复后继续聆听、打断都和英文离线一致，不调用 Google 识别。
6. **快捷命令**：中文识别出的文本先过 `FastCommandRouter`（目前只解析英文/印地语；已有“中文模式”“说中文”等中文切换词），未命中再走模型。后续可补中文快捷短语解析（属于 PHASE 4 范围）。
7. **离线/在线状态规则（核心要求）**：

| 条件 | 行为 | 界面状态 |
|---|---|---|
| 中文 + 离线中文模型已安装 | 只用本地模型识别，不联网 | “离线识别（本地模型）” |
| 中文 + 未安装 + 在线/自动模式 | 用 Android/Google `zh-CN`（可能联网） | 明确显示“在线识别（Google）”，设置页提示 |
| 中文 + 未安装 + 离线模式 | 不调用 Google，不假装离线可用；提示“未安装离线中文语音识别模型，请在设置中下载，或切换到在线模式。” | 错误提示 |
| 英文 | 保持现状（Kroko 离线 / Google 按现有规则） | 不变 |

   任何情况下都不把在线识别显示为离线，也不在离线模式悄悄联网。识别引擎应在日志和状态中可见。

8. **设置与引导**：中文语言提示更新为显示模型是否已安装、下载按钮和大小、当前是离线还是在线识别；新增英文和中文字符串（`values/strings.xml`、`values-zh-rCN/strings.xml`）。

## 4. 测试计划

- 纯逻辑单元测试：`SpeechModelZh.isInstalled()`、`SpeechRouting`（语言 + 两模型安装状态 → 离线/在线/报错）、中文 `clean()` / `isBargeIn()` / 停止词、切换语言加载选择。不依赖真机。
- Robolectric：设置页中文提示、缺失模型时离线模式的错误提示、下载失败提示。
- 真引擎测试（`./gradlew testDebugUnitTest -Preal`，Linux sherpa-onnx）：用模型自带的 `test_wavs` 中文音频验证识别输出非空、端点、部分文本变化；只作为桌面参考，不当作手机速度数据。
- 真机验收（OPPO Reno14 F 5G，需用户配合）：
  1. 安装离线中文模型；飞行模式下说中文命令，能识别并正确回复（中文 TTS）。
  2. 中英混说“打开 YouTube”“播放音乐”。
  3. 唤醒词 “Jarvis” 后直接说命令；回复后继续聆听；说话打断。
  4. 未安装模型 + 离线模式：出现明确错误，不联网，不假装成功。
  5. 长按/后台运行 30 分钟：内存、发热、耗电；与本地 Qwen 1.5B 同时使用时不崩溃。
  6. 关闭麦克风/停止开关后不再监听。

## 5. 风险与未决

- 真实识别准确率和速度尚未在手机上测量；模型大小和许可来自公开资料，未在此环境下载验证。
- 首选模型压缩包 488 MB、含 fp32 文件，必须实现“解包时过滤”，否则峰值存储超过 1 GB。
- 中文回声/打断检测是新逻辑，需要真机调参。
- 本环境没有 Android 真机或模拟器，所有真机项都要用户实测。
- 离线中文识别只解决“听懂”；离线离线大模型和手机动作执行仍取决于 PHASE 3–5。
