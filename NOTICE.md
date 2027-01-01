# NOTICE — 第三方组件与模型归属

本项目以 **AGPL-3.0** 发布（见根目录 `LICENSE`）。以下是运行所依赖的第三方组件与模型权重及其许可证。

**注意区分两层许可**：

- **本项目自身（代码 + 文档）= AGPL-3.0**，带强 copyleft 义务：修改后必须同样以 AGPL-3.0 开源；通过网络提供服务（SaaS）同样属于分发，也必须开放源码。允许商用，但不能闭源。
- **下列第三方依赖与模型权重 = 宽松许可证（MIT / Apache-2.0 等）**，它们本身不传染、允许商用与闭源再分发。但把它们装进本项目时，**本项目的 AGPL 义务不会因此消失**。

## 一、代码依赖

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| Android Gradle Plugin / Kotlin / Jetpack Compose / Room / WorkManager / Navigation / AndroidX Core | Android 客户端 | Apache-2.0 |
| OkHttp / kotlinx.serialization / kotlinx.coroutines | Android 网络与序列化 | Apache-2.0 |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（k2-fsa） | 端侧 ASR / VAD / 声纹 / 音频标签推理框架 | Apache-2.0 |
| [Silero VAD](https://github.com/snakers4/silero-vad) | 语音活动检测（`silero_vad.onnx`） | MIT |
| FastAPI / uvicorn / pydantic / python-multipart | Mac 服务端 Web 框架 | MIT |
| NumPy | 音频数值处理 | BSD |
| [MLX](https://github.com/ml-explore/mlx) / [mlx-lm](https://github.com/ml-explore/mlx-lm) / [mlx-audio](https://github.com/Blaizzy/mlx-audio)（Apple） | Apple Silicon 本地 LLM 推理与 TTS | MIT |
| [Tauri](https://github.com/tauri-apps/tauri) v2 / Rust crates | Windows / Linux 桌面壳 | Apache-2.0 / MIT |
| cryptography | 自签 TLS 证书生成 | Apache-2.0 / BSD-3 |

## 二、模型权重

**部分已入库、部分需自行下载**（2026-12-03 更正：原文笼统写「不入库」，与实际不符）：

| 模型 | 用途 | 许可证 | 官方来源 | 是否已入库 |
| --- | --- | --- | --- | --- |
| 流式 Zipformer 中文 14M（int8 ONNX ×3） | 手机基础离线 ASR（无服务端兜底） | Apache-2.0 | k2-fsa/sherpa-onnx Release `asr-models`：`sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23-mobile.tar.bz2` | ✅ 已入库（约 24 MB，`app/app/src/main/assets/asr_light/`） |
| SenseVoice-Small | 增量轮 ASR（快）；手机可选「语音增强包」 | 《FunASR 模型开源协议 v1.1》（允许使用/修改/分发，需署名出处与作者） | 阿里 FunASR / ModelScope `iic/SenseVoiceSmall` | ❌ 228 MB，不入 APK；手机端在应用内按需下载，Mac 自行下载 |
| Qwen3-ASR-0.6B（int8 ONNX） | 手机可选「精准语音包」；Mac 日终轮首选 ASR（`auto` 模式下模型齐全时优先，支持热词与多语种） | Apache-2.0 | 原模型 `Qwen/Qwen3-ASR-0.6B`；int8 ONNX 包 `k2-fsa/sherpa-onnx` Release `asr-models`（`sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25.tar.bz2`） | ❌ 不入 APK；手机端应用内按需下载「精准语音包」（约 812 MB 压缩包，解压约 941 MB），Mac 自行下载 |
| Fun-ASR-Nano-2512 | 日终轮备选 ASR（Qwen3-ASR 未安装时自动使用，带热词） | Apache-2.0 | HuggingFace `FunAudioLLM/Fun-ASR-Nano-2512` | ❌ 需自行下载 |
| Silero VAD (onnx) | 手机端 VAD | MIT | `snakers4/silero-vad` Releases | ✅ 已入库（2.2 MB） |
| 3D-Speaker ERes2Net base 200k (onnx) | 说话人声纹 embedding（512 维） | Apache-2.0 | 阿里 3D-Speaker（经 sherpa-onnx 导出；文件名沿用旧称 `speaker_ecapa.onnx`，架构是 ERes2Net 不是 ECAPA-TDNN） | ❌ 基础 APK 不含；随手机「语音增强包」下载（37.8 MB） |
| 唤醒词 KWS 模型 (onnx ×3) | 唤醒词检测 | **Apache-2.0**（模型卡口径，见下注） | `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`（k2-fsa / ModelScope `pkufool/...`） | ✅ 已入库（4.5 MB） |
| PANNs audio tagging (onnx) | 非人声过滤 | **模型：Apache-2.0；训练数据 AudioSet：CC BY 4.0** | 经 sherpa-onnx 导出 | ❌ 需自行下载 |
| Qwen3.5-4B（4bit MLX） | 去口气 / 分块 / 总结 | Apache-2.0 | 阿里 Qwen / HuggingFace / ModelScope | ❌ 需自行下载 |
| Ming-3.0-tts-0.5B（MLX 8bit） | 本地 TTS 主后端（常驻子进程合成，空闲自动退出释放内存） | **MIT** | 蚂蚁 inclusionAI / HuggingFace `inclusionAI/Ming-3.0-tts-0.5B`（MLX 版 `mlx-community/Ming-3.0-tts-0.5B-8bit`） | ❌ 需自行下载 |
| whisper.cpp（CLI）+ ggml-small-q5_1 量化模型（可选兜底，默认关闭） | ASR 语言守卫 / 故障兜底（Mac 本地按需子进程） | MIT | `ggml-org/whisper.cpp` | ❌ 需自行下载（不入 APK/仓库） |

> **AudioSet 说明**：PANNs 的非人声检测模型用 AudioSet 训练。AudioSet 是数据集，
> 许可为 **CC BY 4.0**（要求署名），模型权重本身为 Apache-2.0。
> 再分发该权重时，建议在随附说明里标注「训练数据 AudioSet (CC BY 4.0)」。
>
> **KWS 说明**：该唤醒词模型在 ModelScope 模型卡标注 **Apache-2.0**，训练数据为 WenetSpeech L（10000 小时）；
> WenetSpeech 数据集页面标注「仅限非商业用途（CC BY 4.0）」。如需商业闭源分发或对上游数据条款有疑问，
> 请自行向模型/数据发布方确认，或替换为自训唤醒词模型（`keywords.txt` 格式见 `app/app/src/main/assets/kws/`；
> 文本匹配唤醒词仍可独立工作）。

下载与配置步骤见 `server/README.md` 的「模型下载」节。

## 三、字体与图标

项目**不使用任何第三方字体文件**（仓库内无 `.ttf` / `.otf` / `.woff` / `.ttc`），全部渲染依赖操作系统自带字体：

- macOS 壳：SwiftUI `.font(.system(...))` → San Francisco（随 macOS 授权，应用内使用无需额外许可）
- Android：Compose 默认字体 → Roboto（Apache-2.0）
- 桌面壳 / Web 工作台：`ui-monospace, SFMono-Regular, Menlo, Consolas, monospace` 等系统等宽字体栈

因此**不存在字体版权或许可风险**。

应用图标（`macapp/Resources/AppIcon.src/AppIcon-master-1024.png` 及其派生的 macOS / Windows / 托盘 / Web 图标）
为项目自制母版，由 `tools/make-app-icons.py` 生成，未包含第三方图库素材；如对外商用分发，建议自行确认
生成式工具条款或用自绘母版替换。

## 四、数据与隐私

- 仓库不含任何用户数据：音频、转写文本、数据库（`*.db`）、声纹向量、token、密钥均已通过 `.gitignore` 排除。
- 采集到的语料属用户私有数据，仅存于本机，不上传、不含遥测。
- **本仓库不提供训练脚本、训练数据或模型权重，使用者可使用自己的数据另行训练。**
  模型权重与真实语料均由 `.gitignore` 挡在库外，不随仓库分发。

### 关于 git 历史

不要把任何敏感内容提交进公开仓库；模型权重、个人素材与用户数据不入库。

## 五、商标

「此项目」及相关标识为权利人商标。AGPL-3.0 授予的是代码使用权，**不授予任何商标许可**；
再分发时请勿以权利人名义背书或暗示官方关联。
