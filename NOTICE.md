# NOTICE — 第三方组件与模型归属

本项目以 **AGPL-3.0** 发布（见根目录 `LICENSE`）。以下是运行所依赖的第三方组件与模型权重及其许可证。

**注意区分两层许可**：

- **本项目自身（代码 + 文档）= AGPL-3.0**，带强 copyleft 义务：修改后必须同样以 AGPL-3.0 开源；通过网络提供服务（SaaS）同样属于分发，也必须开放源码。闭源商用需另行取得授权。
- **下列第三方依赖与模型权重 = 宽松许可证（MIT / Apache-2.0 等）**，它们本身不传染、允许商用与闭源再分发。但把它们装进本项目时，**本项目的 AGPL 义务不会因此消失**。

> 2026-12-03 更正：本文件此前仍写「MIT License / 无传染性（copyleft）义务」，与根目录 `LICENSE`（AGPL-3.0）及 `README.md` 第一节矛盾——那是 v1.3.29 把 LICENSE 从 MIT 换成 AGPL-3.0 时漏改的，现已对齐。

## 一、代码依赖

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| Android Gradle Plugin / Kotlin / Jetpack Compose / Room / WorkManager / Navigation / AndroidX Core | Android 客户端 | Apache-2.0 |
| OkHttp / kotlinx.serialization / kotlinx.coroutines | Android 网络与序列化 | Apache-2.0 |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（k2-fsa） | 端侧 ASR / VAD / 声纹 / 音频标签推理框架 | Apache-2.0 |
| [Silero VAD](https://github.com/snakers4/silero-vad) | 语音活动检测（`silero_vad.onnx`） | MIT |
| FastAPI / uvicorn / pydantic / python-multipart | Mac 服务端 Web 框架 | MIT |
| NumPy / soundfile | 音频数值处理 | BSD / Apache-2.0 |
| [MLX](https://github.com/ml-explore/mlx) / [mlx-lm](https://github.com/ml-explore/mlx-lm)（Apple） | Apple Silicon 本地 LLM 推理 | MIT |
| [Tauri](https://github.com/tauri-apps/tauri) v2 / Rust crates | Windows / Linux 桌面壳 | Apache-2.0 / MIT |
| cryptography | 自签 TLS 证书生成 | Apache-2.0 / BSD-3 |

## 二、模型权重

**部分已入库、部分需自行下载**（2026-12-03 更正：原文笼统写「不入库」，与实际不符）：

| 模型 | 用途 | 许可证 | 官方来源 | 是否已入库 |
| --- | --- | --- | --- | --- |
| SenseVoice-Small | 增量轮 ASR（快） | MIT | 阿里 FunASR / ModelScope `iic/SenseVoiceSmall` | ❌ 228 MB，需自行下载 |
| Fun-ASR-Nano-2512 | 日终轮 ASR（准，带热词） | Apache-2.0 | HuggingFace `FunAudioLLM/Fun-ASR-Nano-2512` | ❌ 需自行下载 |
| Silero VAD (onnx) | 手机端 VAD | MIT | `snakers4/silero-vad` Releases | ✅ 已入库（2.2 MB） |
| 3D-Speaker ERes2Net base 200k (onnx) | 说话人声纹 embedding（512 维） | Apache-2.0 | 阿里 3D-Speaker（经 sherpa-onnx 导出；文件名沿用旧称 `speaker_ecapa.onnx`，架构是 ERes2Net 不是 ECAPA-TDNN） | ✅ 已入库（37.8 MB） |
| 唤醒词 KWS 模型 (onnx ×3) | 唤醒词检测 | 见 sherpa-onnx 仓库 | `k2-fsa/sherpa-onnx` | ✅ 已入库（4.5 MB） |
| PANNs audio tagging (onnx) | 非人声过滤 | **模型：Apache-2.0；训练数据 AudioSet：CC BY 4.0** | 经 sherpa-onnx 导出 | ❌ 需自行下载 |
| Qwen3.5-4B（4bit MLX） | 去口气 / 分块 / 总结 | Apache-2.0 | 阿里 Qwen / HuggingFace / ModelScope | ❌ 需自行下载 |
| Ming-3.0-tts-0.5B（MLX 8bit） | 日报语音播报 | **MIT** | 蚂蚁 inclusionAI / HuggingFace `inclusionAI/Ming-3.0-tts-0.5B`（MLX 版 `mlx-community/Ming-3.0-tts-0.5B-8bit`） | ❌ 需自行下载 |
| whisper.cpp + large-v3-turbo（可选兜底） | ASR 兜底后端 | MIT | `ggml-org/whisper.cpp` | ❌ 需自行下载 |

> **AudioSet 说明**：PANNs 的非人声检测模型用 AudioSet 训练。AudioSet 是数据集，
> 许可为 **CC BY 4.0**（要求署名），模型权重本身为 Apache-2.0。
> 再分发该权重时，建议在随附说明里标注「训练数据 AudioSet (CC BY 4.0)」。

下载与配置步骤见 `server/README.md` 的「模型下载」节。

## 三、字体

项目**不使用任何第三方字体文件**（仓库内无 `.ttf` / `.otf` / `.woff` / `.ttc`），全部渲染依赖操作系统自带字体：

- macOS 壳：SwiftUI `.font(.system(...))` → San Francisco（随 macOS 授权，应用内使用无需额外许可）
- Android：Compose 默认字体 → Roboto（Apache-2.0）
- 桌面壳 / Web 工作台：`ui-monospace, SFMono-Regular, Menlo, Consolas, monospace` 等系统等宽字体栈

因此**不存在字体版权或许可风险**。

## 四、数据与隐私

- 仓库不含任何用户数据：音频、转写文本、数据库（`*.db`）、声纹向量、token、密钥均已通过 `.gitignore` 排除。
- 采集到的语料属用户私有数据，仅存于本机，不上传、不含遥测。
- **训练语料入训前必须脱敏**：`tools/training/sanitize_audit.py` 退出码 0 才放行。
  真实人名词表只在各开发机的内部工作区维护，**不进本仓库**；
  本仓库的文档只保留计数与判定方法，不保留人名字面。

### 关于 git 历史（如实说明，2026-12-04 复审）

本仓库公开于 `github.com/symi-daguo/digital-human-corpus`。历史上有过三类问题，处置状态**如实**如下：

| 问题 | 现状 |
|---|---|
| 早期提交曾入库真实门店语料（`lora/data/`）与训练产物（`lora/releases/`） | 2026-12-03 `git filter-repo` 已从**可达历史**（`main` 与各 tag）移除 |
| 早期提交与一个历史 tag 含真实 Apple ID 邮箱 | **尚未清除** |
| 早期提交含内网 IP 字面量 | 工作树已改占位符；**历史 commit 仍带原值** |

**未解决的边界（请勿误读上一版声明）**：

GitHub 对公开仓库的不可达对象长期保留，且**可按 SHA 直接访问**。
2026-12-04 实测：2026-12-03 purge 之前的 commit 仍返回 HTTP 200，
contents API 可直接下载当时的原始语料。因此 `force-push` **不能**清除这类对象，
只有两条路：仓库所有者向 GitHub Support 申请 GC，或删除并重建同名仓库。

**由此得出的操作纪律**：在上述残留被彻底清除之前，
**不要把任何新的敏感内容提交进本仓库**——它一旦进过历史，就只能靠上面两条路清除。
上一版本节曾声明「已从全部历史移除、无内网地址字面量残留」，与事实不符，已于本版更正。

## 五、商标

「此项目」及相关标识为权利人商标。AGPL-3.0 授予的是代码使用权，**不授予任何商标许可**；
再分发时请勿以权利人名义背书或暗示官方关联。
