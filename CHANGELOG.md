# 变更日志

本文件记录当前公开主线的版本演进（自 0.0.1 起）。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [0.6.1] - 2027-01-02

### 修复

- **Mac 打包脚本覆盖启动器导致适配器支持丢失**：`macapp/Scripts/build.sh` 原先在内嵌 Python 步骤后又用 heredoc 重写一遍 `run-llm.sh`，把 `server/run-llm.sh` 里的第三参（LoRA 适配器目录）静默覆盖成旧版。改为直接复制 `server/run-llm.sh`（唯一来源），自检新增 3 项：`run-llm.sh` 含 `--adapter-path`、`config.py` 含 `DH_LLM_ADAPTER_PATH`、`llm.py` 请求体含 `adapters`。
- **文档表述对齐实测**：适配器配置在窗口内后端运行时下一次请求即自动切换（清空或移除即回基座），无需重启后端；更新 schema 帮助文案与部署文档。

### 新增测试

- `server/tests/test_core.py` 新增 `AdapterPathTests`：覆盖目录/文件校验、`llama`/无效路径忽略，以及 `_chat_openai` 在有效/无效适配器下是否正确带或不带 `adapters` 字段。

### 验证（全部通过）

- **服务端单测**：`python3 -m unittest discover -s server/tests` → **96/96 通过**（含新增 2 条）。
- **安卓**：`:app:testDebugUnitTest :app:assembleRelease` 通过，JVM 单测 **12/12**；APK 79,238,199 字节（约 75.57 MiB），SHA256 `77f0aefe17f32ec6f5baa3d5c40a6504c96025e08e526970948cd148de83ba58`（versionCode 165）。
- **Mac 桌面端实装**：0.6.1 桌面包重新构建、自检 12 项全过、ad-hoc 签名校验通过并安装到 `/Applications/数字人服务.app`，LaunchAgent 重新加载后 `/api/health`（HTTPS 8766 与 HTTP 8767）均为 `ok`，`/api/console/state` 返回 `service.version = 0.6.1`；安装后的 `run-llm.sh`、`llm.py`、`config.py` 与仓库逐字节一致。生产 `env.local` 未配置适配器，线上继续跑基座模型。
- **适配器链路端到端**：用独立临时模型服务（不占生产 1235）验证安装包内 `llm.py`：配置有效适配器时输出与基座不同，清空配置即回基座（实测验证窗口内热切换）。该测试适配器 A/B 质量未达标，验证后已删除。
- **手机真机**：Redmi 25053RT47C（Android 17）覆盖安装 `versionCode=165` / `0.6.1`，双前台服务与采集运行正常、PSS 约 132 MB、SwapPSS 约 212 KB，FATAL/应用 Error 0；Mac 当日 `api.log`、`llm.log` 错误 0。

### 清理（仓库外私有训练目录）

- 删除确定不再使用的 **2.0 GB Granite V5 实验权重**（当前无任何配置/进程引用）、维度不兼容的 v1/v2 LoRA、A/B 未达标的 v3 适配器与中间数据/日志；私有目录从 18 GB（含解压权重）收敛至约 523 MB（主要为可复用 Python/MLX 环境）。
- 目录重新归类为：`corpus_sources/`（术语表与教师样本源）、`data/`（统一生产提示词的 train/valid/test_gold/test_prod）、`scripts/`（`build_dataset.py` / `train_lora.sh` / `eval_model.py`）、`venv/`、`logs/`、`eval/ab_summary.json`。
- 三个脚本均实跑验证：重新构建的数据集与先前切分数完全一致（train 2437 / valid 288 / test_gold 48 / test_prod 526），`train_lora.sh` 通过语法检查，`eval_model.py` 参数入口正常。

## [0.6.0] - 2027-01-02

### 新增

- **Mac 本地清洗可选 LoRA 适配器**：新增 `DH_LLM_ADAPTER_PATH=<目录>`（目录含 `adapter_config.json` 与 `adapters.safetensors`）。仅 `mlx` 后端生效，`llama` 后端忽略；启动 `mlx_lm.server` 时传 `--adapter-path`，请求体同时携带 `adapters` 字段（mlx-lm server 的 `--adapter-path` 只在 `model="default_model"` 时自动生效，生产请求使用模型目录绝对路径，不显式带该字段会静默不加载适配器）。目录无效会告警并回退基座；留空只用基座。
- **配置与示例**：`CONFIG_SCHEMA` 新增「本地 LoRA 适配器（可选）」；`server/env.local.example`、README、`server/README.md`、`docs/deployment.md` 补充用法与私有语料边界。
- **私有训练资产分离**：私有语料、训练数据、权重与适配器统一放在仓库外专用目录（目录名与内容不入库、不提交）；仓库内旧的 `lora/`、`training-windows/` 已迁出，`.gitignore` 继续排除。

### 训练与评测记录（私有语料，不入库）

- 环境：Apple Silicon 32GB + MLX 0.33.0 + mlx-lm 0.32.2；Qwen3.5-4B 4bit 解量化为 fp16；LoRA rank 8 / scale 2.0 / 最后 8 层、`mask-prompt`、`grad-checkpoint`、`clear-cache-threshold=256M`、batch 1、seq 448、420 iters。
- 资源：训练进程与系统峰值约 13–14 GB wired，未触发 swap 失控；最终适配器 15 MB。
- A/B（私有留出集 48 条，不含训练日期）：适配器未超过基座（去口气率下降、输出更接近原始口语），**未启用适配器**，线上继续使用基座模型。训练脚本、数据、适配器与逐样本评测保留在仓库外私有目录。

### 验证

- Gradle `:app:testDebugUnitTest :app:assembleRelease` 通过，JVM 单测 12/12；APK 79,238,199 字节（约 75.57 MiB），SHA256 `58ac20945c5b403ff5d60aff901f686bcd826e69b77b028f3b35635261690465`（versionCode 164）。
- 真机 Redmi 25053RT47C（Android 17）覆盖安装 `versionName=0.6.0`：双前台服务运行、采集正常，未覆盖用户数据。
- 服务端：适配器加载路径用独立临时实例验证（`adapters` 字段可使输出与基座产生差异；无适配器或无效目录回退基座），生产 1235 未加载适配器。

## [0.5.1] - 2027-01-02

### 修复

- **重型后端空闲释放竞态**：`LocalPipeline` 的空闲释放任务若已排队等锁，旧任务会在新一轮转写刚结束、引擎被重新调度时把引擎误关（下次转写白等 1-2 秒冷加载）。加 `idleGeneration` 代数令牌，取消/重排后旧任务自动作废。
- **注释与实现对齐**：`LocalPipeline` 类头与 `withAsr` 注释仍写「ASR 常驻不释放」，更新为轻/中量常驻、重型后端按需加载/空闲释放的真实策略；`libs.versions.toml` 注释里的 Kotlin/KSP 版本号同步为 2.5.0 / 2.3.16。

### 改进

- **语音增强包下载主源切换**：与精准包一致，主源改为 GitHub Release 资产经 gh-proxy.com（站点直链自动回退），避免 cnsymi.cn 约 0.4 MB/s 的慢速下载。
- **死代码清理**：删除 `ModelPackManager` 中无调用方的 `VOICE_PACK_ID`、`QWEN_PACK_ID`、`voiceInstalledBytes()`、`qwenInstalledBytes()`。

### 技术栈（2027-01-02 核对官方源）

- 桌面壳：`@tauri-apps/cli` 2.12.2 → **2.13.1**；Rust 锁文件 `tauri` 2.11.5 → **2.13.1**、`tauri-build` 2.8.1、`tauri-plugin-single-instance` 2.5.5、`tauri-plugin-autostart` 2.7.0；`cargo check` 通过。
- Android：AGP 9.5.3、Kotlin 2.5.0、KSP 2.3.16、Compose BOM 2026.12.00、OkHttp 5.5.1、Ktor 3.6.3、sherpa-onnx 2.0.4 —— 核对 Google Maven / Maven Central / GitHub Releases 均为当前最新稳定版，无需升级。
- 服务端：requirements 区间已覆盖 PyPI 最新（fastapi 0.170.9、starlette 1.11.2、uvicorn 0.58.0、pydantic 2.14.4、cryptography 51.0.1、sherpa-onnx 2.0.4、numpy 2.6.0、mlx-lm 0.32.2、mlx-audio 0.6.13、python-multipart 0.0.37）。
- Node 要求不变：`engines.node >= 24`（本机 v26.13.1 执行 npm/tauri）。

### 验证

- Gradle `:app:testDebugUnitTest :app:assembleRelease` 通过，JVM 单测 12/12；APK **79,238,199 字节**（约 75.57 MiB），SHA256 `c90c088f5d3332082200230381640107eab892cdb43013c0aca9edb0bf964a0e`（versionCode 163）。
- 真机 Redmi 25053RT47C（Android 17）覆盖安装 `versionName=0.5.1`：Guard/Capture 双前台服务运行、采集循环正常；精准包与增强包数据保留，ASR 后端自动为 qwen3；6.2s 英文样本冷加载 4.56s、热态 1.56s（RTF 0.25）文本正确；加载态 PSS 1.72 GB、空闲 60 秒释放后回落；无 FATAL/应用 Error。
- 桌面壳 `cargo check` 通过（tauri 2.13.1）。

## [0.5.0] - 2027-01-01

### 新增

- **手机可选「精准语音包」（Qwen3-ASR-0.6B int8）**：设置 → 语音与角色新增卡片，按本机内存与可用存储给出建议（≥8 GB 且 ≥2.5 GB 可用存储推荐；6–8 GB 可安装；<6 GB 不建议）。下载 851,917,495 字节（约 812 MB，解压约 941 MB），SHA256 `cda9f7bc5541808c92813dbdf90c585537d8ac26b07f272cb9be437faaaeac5e`；安装包经 GitHub Release 资产（`model-packs-v1`，经 gh-proxy.com 主源）+ `cnsymi.cn` 站点直链回退，支持断点续传与 SHA256 校验。
- **ASR 优先级**：精准包（Qwen3-ASR）> 离线语音增强包（SenseVoice + 声纹）> 内置轻量流式 ASR；卸载后自动回退。
- **重型后端内存策略**：Qwen3-ASR 不在启动时预热；冷加载约 1.5 GB（实测 PSS 1.54 GB / Native 1.42 GB）；连续转写 native 超 2.2 GB 或满 8 段立即重建回收，空闲 60 秒自动整引擎释放（实测释放后 PSS 回到约 190 MB）。
- **多源下载与并发防护**：`ModelPackManager` 统一下载器 `fetchToFile`，校验 `Content-Range` 起点与目标字节数；重复点击/并发下载用 AtomicBoolean 锁拒绝；下载临时文件异常（≥ 目标大小或续传起点不一致）自动清理重下。

### 修复

- 修掉 0.5.0 开发期实测抓出的两个下载缺陷：页面作用域取消后阻塞 IO 仍继续写同一 tmp 导致文件超长（962,673,626 / 851,917,495）；续传未校验 `Content-Range` 起点。语音增强包下载同步受益。

### 验证（Redmi 25053RT47C，Android 17，0.5.0 / versionCode 162）

- Gradle `:app:testDebugUnitTest :app:assembleRelease` 通过，JVM 单测 12/12；APK **79,238,199 字节**（约 75.57 MiB），SHA256 `aeecb88bf69db51684d846d2e25fc0f01f3bf2acfd1333790dd289b56ef3b3b2`。
- 真机应用内下载安装：gh-proxy 主源速率约 50–90 MB/s，812 MB 下载 + 解压 + 校验全程约 1.5 分钟；安装后设置页显示「已安装：离线转写使用 Qwen3-ASR（0.6B）」。
- 真机识别实测：5.6s 中文样本冷加载 4.44s、热态 1.34–1.57s（RTF 0.24–0.28），文本正确；19s 英文样本 4.26s（RTF 0.224），与 Mac 端 Qwen3-ASR 结果一致；17s 混合语种样本输出正确（此前「俄语」误判为测试脚本把 44.1kHz 音频按 16kHz 送检所致，非模型问题）。
- 内存实测：单次冷加载 PSS 1.54 GB / RSS 1.67 GB；连续 7 段 Native 稳定在 1.57 GB，第 8 段触发重建；19s 长段 Native 升至 2,315 MB 立即触发 `native>2200MB` 重建；空闲 60 秒日志「ASR 重型后端空闲 60s，已释放内存」，PSS 回到 190 MB。
- 双前台服务（Guard / Capture）保持运行，采集循环正常，无 FATAL EXCEPTION / 应用 Error。

## [0.4.1] - 2027-01-01

### 新增与改进

- **按手机内存/存储推荐语音增强包**：设置页卡片读取本机总内存与 `filesDir` 可用存储，显示建议——≥6GB「推荐/建议安装」并显示推荐徽标（6–8GB 提示可能被后台回收），<6GB「建议保持轻量基础包」，可用存储 <600MB 时禁用下载并提示清理空间；下载后仍可在同一卡片移除。
- **线上展示页文案同步**：`docs/showcase/index.html` 把旧「318 MiB / APK 内置 SenseVoice 与声纹」全部改为「约 76 MiB 轻量离线识别 + 应用内可选语音增强包（约 188 MB）」，并同步模型权重边界与 FAQ 说明。
- **版本文档同步**：VERSION / Android（versionCode 161）/ 桌面壳 / Skill / README / NOTICE / 部署文档统一到 0.4.1。

### 验证

- Gradle `:app:testDebugUnitTest :app:assembleRelease` 通过，JVM 单测 12/12；APK 79,238,199 字节（约 75.57 MiB），SHA256 `594721cd2f3b65e9b4ecfd2d637c8b819973ba3cf32126125612fcde9f77ebca`。
- **50 段现场录音对照（2–15s，合计 244s）**：轻量 14M ASR 空输出 **16/50**（RTF 0.012）；SenseVoice 空输出 **0/50**（RTF 0.017）；Qwen3-ASR-0.6B 空输出 **11/50**（RTF 0.113）。结论：轻量 ASR 只能当无包保底，不能替代增强包；因此把「推荐安装」阈值下调为 ≥6GB，避免伙伴误以为基础包已够精准。
- 真机 Redmi 25053RT47C 覆盖安装 `versionName=0.4.1`；设置 → 语音与角色实测显示「已安装：SenseVoice + 声纹」与「本机约 10 GB 内存：推荐安装，离线高精度转写与声纹都可用（常驻约 300–500 MB）」；Guard/Capture 双前台服务运行、采集循环正常。

## [0.4.0] - 2027-01-01

### 新增与改进

- **APK 从 318 MiB 降到 76 MiB（79,221,811 字节，-76%）**：基础手机包只保留约 24 MB 的轻量流式 ASR（`assets/asr_light/`，流式 Zipformer 中文 14M int8 ×3 + tokens），SenseVoice（228 MB）与声纹（37.8 MB）移出基础 APK。
- **手机端离线语音增强包（按需下载）**：设置 → 语音与角色 → 离线语音增强包，下载约 188 MB（解压约 266 MB）zip 到应用私有目录；支持 HTTP Range 断点续传、下载后 SHA256 强校验、Zip 路径穿越校验、原子替换与失败保留断点重试；安装/移除后自动释放旧 ASR 与声纹实例，无需重启 App。
- **两级离线 ASR**：未装增强包时用轻量流式 ASR 兜底，保证无服务端也能离线识别；安装增强包后自动切到 SenseVoice int8（从 `filesDir/model-packs/voice/sensevoice/` 经 filesystem 路径加载，不再放 APK），恢复原线上精度。
- **声纹优雅降级**：基础包无声纹模型时 `VoiceprintEngine.init` 直接返回 false、不崩溃不刷日志，采集继续；安装增强包后声纹恢复（512 维，selftest 通过）。
- **无服务端/本机模式同样可用**：增强包入口不依赖 Mac 连接；下载只占应用私有目录、不需要存储权限。
- **文档与许可**：README、deployment、NOTICE 同步 0.4.0 模型清单、语音增强包大小/SHA256 与 Apache-2.0 归属（asr_light 入库）；版本 0.4.0（Android versionCode 160）同步各端与展示页。

### 验证（Android 构建 + 真机）

- Gradle：`:app:testDebugUnitTest :app:assembleRelease` **BUILD SUCCESSFUL**，JVM 单测 **12/12**（0 失败）；APK 79,221,811 字节，SHA256 `7c7291147a56f7ba9e786b2600e1a8d59bcc9bb0c75c6ad3681845729d02764c`。
- **真机基础包（Redmi 25053RT47C，Android 17，`versionName=0.4.0`）**：覆盖安装后 Guard/Capture 双前台服务为 `isForeground=true`，采集循环运行；无增强包时无声纹/ASR 崩溃。
- **基础轻量 ASR 实测**：经手机本地 API `/api/v1/asr/transcribe` 转写 5.61s 中文样本，结果「对我做了介绍那么我想说的是大家如果对我的研究感兴趣」，耗时 **172ms**，RTF **0.031**。
- **增强包下载安装实测**：真机 Wi-Fi 下载 188MB 包，UI 进度从 1% 到 100% 后解压安装成功，状态变为「已安装：SenseVoice + 声纹」；SHA256 校验通过。
- **增强后 ASR / 声纹实测**：同一样本切到 SenseVoice，输出「对我做了介绍啊，那么我想说的是呢，大家如果对我的研究感兴趣呢。」，耗时 **1287ms**，RTF **0.229**；`/api/v1/voiceprint/selftest` 返回 `ok=true, dim=512, ms=301`。
- **稳定性**：下载/解压/切换 ASR 全程同一 PID 22057；总 PSS 531,965 KB、SwapPSS 124 KB；双前台服务保持；logcat 无 `FATAL EXCEPTION` / 应用 Error 刷屏。

## [0.3.0] - 2027-01-01

### 新增与改进

- **手机设置页分组折叠（0.3.0）**：原先 14 张卡片平铺、首屏要滑很久；现按信息架构收为 5 组——
  `服务与连接`（算力模式 / Mac 服务连接 / Agent 接入）、`采集与触发`（触发方式 / 采集时段 / 每日流程）、
  `语音与角色`（声纹角色 / 行业词表 / 实时对话）、`后台与存储`（后台保活 / 手机存储）、
  `数据与洞察`（备份导出 / 今日洞察）。默认全部折叠为「标题 + 一行摘要」，
  点按展开后仍用原有卡片与平板双列布局；离开页面再回来自动回到折叠态。
- **保存区固定可见**：`保存设置 / 还原` 与当前运行状态固定在分组之后，折叠时与 5 个分组一屏可见，不再需要翻到底部。
- **本机模式自动精简**：`仅本机` 算力模式下继续隐藏 Mac 服务连接、行业词表、数据备份与今日洞察，
  连「数据与洞察」分组本身也不显示；不出现点了只会报「未连接」的空入口。
- **可访问性**：分组标题触控区最小高度 48dp，展开/收起图标带随状态变化的 `contentDescription`。

### 验证（Android 构建 + 真机）

- `./gradlew :app:testDebugUnitTest :app:assembleRelease`：**BUILD SUCCESSFUL**，JVM 单测 **12/12 通过**（0 失败 0 跳过）；release APK 318 MiB（本次未调整内置模型资源，模型外置与轻量 ASR 另行走真机 A/B）。
- **真机覆盖安装（Redmi 25053RT47C，versionCode 159，同正式签名）**：`versionName=0.3.0`；`GuardService` 与 `CaptureService` 均为 `isForeground=true`，采集循环持续运行。
- **设置页逐项核对**：默认 5 个分组全部折叠，加保存卡片一屏展示（1280×2772 屏实测无需滚动）；点开「服务与连接」正常展开算力模式、Mac 连接与 Agent 接入卡片，再点可收起。
- **稳定性**：安装后 PID 17893 在页面切换与设置展开期间不变；`dumpsys meminfo` 总 PSS 433,643 KB、SwapPSS 133 KB；logcat 无 `FATAL EXCEPTION` / 应用 Error 刷屏。

## [0.2.0] - 2026-12-31

### 新增与改进

- **日终 ASR 接入 Qwen3-ASR-0.6B int8（`sherpa-onnx` 原生后端）**：
  - 基于现有 `sherpa-onnx >=2.0.4` 的 `OfflineRecognizer.from_qwen3_asr` 推理，**零新增 Python 依赖、不依赖 PyTorch**，Windows / macOS / Linux 一致支持。
  - `DH_ASR_BACKEND_FINAL` 默认改为 **`auto`**：模型目录（默认 `$DH_MODEL_DIR/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`，可用 `DH_QWEN3_ASR_DIR` 指定）必需文件齐全时优先使用 Qwen3-ASR；**未安装模型时自动回退 Fun-ASR-Nano**，老用户升级后无感兼容。
  - 新增热配置 `DH_QWEN3_ASR_MAX_TOKENS`（默认 256，按段限制输出上限防失控）、`DH_QWEN3_ASR_MAX_TOTAL_LEN`（默认 512，控制 KV cache 内存占用），均可在工作台「设置 → 转写」热修改。
  - 增量轮默认仍为 `SenseVoice-Small`（秒级快稿不变）；Qwen3-ASR 为离线自回归精修后端（非流式、无词级时间戳）。
- **TTS 改为 Ming 常驻 worker 子进程（`tts.py` 自承载 worker 入口，零新增代码文件）**：
  - 权重在 worker 子进程内只加载一次、连续多句复用，解决旧版「每句新起进程冷加载 1.5GB 导致实时对话退回 `say` 机器人音」的痛点；实测热态每句合成 **1.4～2.5 秒**（RTF 约 0.43～0.47）。
  - **空闲整进程退出回收**：worker 空闲超过 `DH_TTS_IDLE_SEC`（默认 **120 秒**，热配置）自动关闭，OS 完整收回约 1.9GB 内存；接入原有后台 `tts.reap_idle()` 定时钩子。
  - **看门狗与永不哑声**：父进程管道通信带超时保护，worker 卡死或异常立即终止子进程释放内存并自动回退 `say` 等下一可用后端；`_ming_ready` 改为纯文件查找不触发主进程导入 MLX 库，保持主服务轻量。
  - 新增 `DH_TTS_FAST_BACKEND`（实时对话播报后端，默认 `auto` 优先 Ming 自然女声，可选 `say` 秒出声）与可选声音参考克隆 `DH_TTS_REF_AUDIO` / `DH_TTS_REF_TEXT`（**必须成对填写才启用**，避免 `mlx_audio` 自动联网拉取外部 Whisper 模型）。

### 修复

- **修复 `Fun-ASR-Nano` 热词分隔符不匹配**：配置层 `DH_ASR_HOTWORDS` 为空格分隔，但 `sherpa-onnx` 的 `from_funasr_nano` 参数要求**逗号分隔**，旧版直接传空格串导致整串被当成单个词、热词基本失效。现统一由 `_hotwords_csv()` 转换（Qwen3-ASR 同样使用逗号热词），并为 Fun-ASR-Nano 限定生成 token 上限。
- **修复模型子进程热切换后端不生效**：`model_rpc` 请求新增 `cfg_sync` 快照（后端选择、Qwen3 参数、模型目录）与热词同步给 `model_worker`，变更时自动清识别器缓存重建，无需重启 worker 子进程。
- **防止子进程异常时把大模型回退加载进主服务进程**：`model_rpc.call_asr` 在 worker 连续两次不可用（如 C++ 层直接退进程导致 EOF）时不再回退到主进程内加载模型，改为返回空串并记 warning（`pipeline` 对日终重转保留增量稿、对增量延后重试，原始 wav 不丢），保护主服务内存稳定。
- 跨平台 WAV 转换补充纯 `numpy` + `wave` 重采样回退（无 `afconvert` 环境也可统一输出 16kHz 单声道 16bit WAV）。

### 本机候选模型实测取舍（避坑记录）

以下候选均在本机真实跑过，因未达「更低内存、更小体积、更好效果」标准而**不引入仓库依赖**：

- `Kokoro-82M` int8 中文模型：Mac CPU RTF 实测约 0.68～0.95，纯词表前端对 `KNX`、`HomeKit` 词表外缩写直接跳过（OOV），且不支撑声音克隆。
- `MOSS-TTS-Nano-100M` ONNX 版：官方宣传 0.1B 轻量，但本机 CPU 实测峰值 RSS 约 **6.8GB**，贪心解码下出现不触发停止、单句跑满 30 秒上限耗时约 38 秒的情况。
- `Ming-3.0-tts-tiny`：名称带 tiny，实际为 **7.9B-A1.3B MoE** 架构，4bit 量化权重实测约 **6.3GB**，不符合轻量目标。

### 验证（Mac 生产 + Android 真机实测）

- **同音频 ASR 对比**：
  - 现有 Fun-ASR-Nano 在 22.8s / 51s 测试段出现「九九九…」「我的我的…」自回归死循环（输出至 token 耗尽挤掉后半句），加载 RSS 约 **2.29GB**；SenseVoice 在 51s 段吞成十余字、纯静音幻觉「我。」。
  - Qwen3-ASR 同段完整输出不陷入死循环、纯静音与纯噪声输出为空；配标准大小写英文热词后 `KNX` / `Matter` / `HomeKit` 输出正确；单实例冷加载 RSS 约 **1.5GB**。
  - **Android 真机现场原声实测**（22.4s 音频）：增量 SenseVoice 把 英文单词 `GitHub` 误识为 `get up`；Qwen3-ASR 正确识别出 `GitHub` 且中文正文断句与同音错字更少。
- **自动化测试**：Python 单元测试 **94 项全部通过**（新增 8 项后端护栏与热词回归测试）；推送与 TTS 自检脚本 `check_push_and_tts.py` **37/37 通过**；Android `testDebugUnitTest` 与 release 构建通过。
- **Mac 生产 0.2.0 实测**：HTTP 接口 `/api/tts/synthesize` 首句冷启后连续两句耗时 **2.46s / 1.61s**；默认 `DH_TTS_IDLE_SEC=120` 到期日志实测输出 `tts worker stopped (idle>120s), memory released` 且子进程退出无残留；主服务进程跑完 TTS 与多轮真机转写后 `footprint` 保持约 **69～118MB**（模型均在独立子进程）；运行日志无 ERROR 刷屏与 Traceback。
- **Android 真机（0.2.0 / versionCode 158，同正式签名覆盖安装）实测**：覆盖安装数据与配置保留，覆盖前旧会话最后一段自动补传成功，新旧段号连续衔接无跳号；连续切换全部底部页签、深滑设置页、切外部系统 App、回桌面 20 秒期间进程 PID 不变、`recordLoop` 新增为 0、无 `FATAL` 崩溃、前台服务 `isForeground=true`；向 Mac 上报 `0.2.0` 遥测心跳正常，新会话音频段连续落库并完成转写。

## [0.1.12] — 2026-12-28

补齐 whisper.cpp 可选回退的内存与防幻觉护栏，修复手动对话被中断后采集不恢复的问题，并为构建默认瘦身（只出 arm64 安装包）。

### 新增

- **whisper.cpp 回退资源与幻觉护栏**（仅在本地配置 `DH_WHISPER_BIN` / `DH_WHISPER_MODEL` 后启用，APK 不包含也不增加任何 whisper 文件）：
  - 子进程按需启动、跑完即退出（闲置内存 0MB）；独立进程组运行，单次超时 `DH_WHISPER_TIMEOUT`（默认 120 秒，原硬编码 600 秒）到期后整组 `SIGKILL` 并 `wait` 回收，防止孤儿进程残留占内存。
  - 声能门槛 `DH_WHISPER_MIN_RMS`（默认 150，约 -46.6 dBFS）：实测 Whisper 对纯静音/噪声会凭空编造字幕，低能量段直接跳过不喂模型。
  - 加 `-mc 0` 关闭跨窗口文本上下文（对应官方 `condition_on_previous_text=False`），减少循环重复幻觉；`-t` 限制线程数 `DH_WHISPER_THREADS`（默认 4、上限 8），避免抢满 CPU。
  - 上述参数与 `DH_WHISPER_BIN` / `DH_WHISPER_MODEL` 加入工作台「设置 → 转写」支持热更新。

### 修复

- **全新安装未填服务端地址导致 App 崩溃并连带采集重启（严重）**：release 包 `BuildConfig.DEFAULT_MAC_HOST=""`，新装未填 `macIp`/`relayAddress` 时进入设置页会并发触发多个网络请求。其中 `SettingsPage.InsightsCard` 在 `LaunchedEffect`（主线程）里直接调用阻塞的 `MacClient.fetchSummary()`，而 `fetchSummary` 把 `Request.Builder().url(...)` 写在 `try` 外，OkHttp 抛 `IllegalArgumentException: Invalid URL host: ""` 未被捕获，主线程 FATAL 杀进程，前台采集服务随之崩溃重启（R8 `mapping.txt` 精确还原类名与行号定位）。
  双层防线修复：
  - `Endpoints`：`normalizeHost` 容忍手填 `http(s)://` 前缀、多余 `:port`、尾部路径并处理 IPv6 方括号，`isValidHost` 严格拦截空串/空白/分隔符；`tcpAlive` 与 `GuardService.tcpProbe` 对空/坏 host 直接判不可达（避免 Java `InetSocketAddress("", port)` 把空地址当 `localhost` 误连手机本机）；`relay()` 拒绝畸形中转地址。
  - `MacClient`：`url()` 统一用 OkHttp 官方 `toHttpUrlOrNull()` 预校验，非法地址只抛受控 `IOException`（不再泄漏 `IllegalArgumentException`）；`uploadSegment`、`fetchReport`、`fetchSummary`、`triggerBackup`、`downloadBackup`、`restoreBackup`、`fetchTtsPreview`、`markNow` 等原先写在 `try` 外的请求构造全部收进 `try/catch`，按各方法原契约返回 `null`/`false`（上传失败仍走 WorkManager 退避重传，不丢数据）。
  - UI/协程层：`InsightsCard` 的网络调用移到 `Dispatchers.IO` 并加 `runCatching`；`AppViewModel` 中未保护的 `viewModelScope` 网络/数据库协程全部补 `try/catch`（显式重抛 `CancellationException` 不吞取消），测试播报 `_ttsTesting` 用 `finally` 复位；`saveSettings` 保存后立即 `Endpoints.invalidate()`，改掉旧缓存最长滞留 60 秒的问题。
- **声纹表未建先查报错**：`SpeakerStore` 所有读写入口先 `ensureTable`，并用进程内原子标记缓存建表结果（建好后不再每次跑 `PRAGMA`），消除全新安装首次打开角色列表时的 `no such table: speaker` SQLite 报错日志。
- **手动对话无语音提示误导与定长录音取消延迟**：`recordVadWav` 在 5 秒未检测到说话声时也返回 `false`，原先统一提示「麦克风被占用或没有权限」误导用户；改为如实说明「麦克风不可用，或 5 秒内未检测到说话声」。`recordFixedWav` 循环补上 `currentCoroutineContext().isActive` 检查，固定秒数录音在协程取消时立即退出并进入恢复分支。
- **Android 手动对话被切换界面/取消打断后不恢复采集**：`TalkController.manualTalk` 原先「暂停主采集 → 录音 → 恢复主采集」没有 `finally` 保护，协程取消或中途异常会跳过恢复指令。现改为 `try/finally` 并在 `NonCancellable` 中发送恢复指令；`recordFixedWav` / `recordVadWav` 遇到协程取消时不再吞掉 `CancellationException`（保证异常路径立即走到恢复分支）。

### 变更

- **APK 默认构建瘦身与旧产物清理**：`splits.abi` 默认只构建 `arm64-v8a`、`isUniversalApk` 默认改为 `false`（此前默认一次生成 arm64/armv7/x86_64/universal 四个包约 1.37GB）。需要其它架构或多架构合集时显式传 `-PabiFilters=...` 与 `-PuniversalApk=true`。`tools/install-apk.sh` 默认 APK 路径同步为 `app-arm64-v8a-release.apk`，文档同步更新。远端 GitHub 只保留当前 `0.1.12` 的 Release，旧小版本 Release 在发布后清理。
- 版本号 `0.1.11` → `0.1.12`（Android versionCode 157）。

### 验证

- whisper.cpp 升级到官方最新稳定 **1.9.6**（MIT）；实测对比 `ggml-small-q5_1.bin` 与 `ggml-large-v3-turbo-q5_0.bin`：前者峰值 RSS 约 528MB（后者约 850MB），8.28 秒中文语音约 1.1 秒转完且汉字内容准确；跑完后无残留 `whisper-cli` 进程，主服务 footprint 前后保持约 65MB 不变。
- Python 单测 **86 项**全部通过（含新增 `WhisperFallbackGuardTests` 4 项）；`server/tools/check_push_and_tts.py` **37/37** 通过。
- Android JVM 单测 **12 项**全部通过（含新增 `EndpointSafetyTest` 7 项：在纯 JVM 上用真实 OkHttp 逐个调用所有公开 `MacClient` 网络方法，验证空地址、纯空格、`http://`、畸形 host 下只返回降级值不抛未捕获异常，并验证 IPv6 与 `%20` query 拼 URL 不被二次编码）；`testDebugUnitTest` 与 `assembleRelease` 构建通过，只生成单个 arm64 APK（318 MiB）；签名证书与上一版 OTA 托管包一致（可直接覆盖安装）。
- 最终 release APK 全新安装到模拟器（API 36）做零拼接切换矩阵（全程持续流式抓 logcat 防缓冲区回卷丢日志，每秒轮询 PID）：
  - 场景覆盖：反复切全部底部页签并深滑设置到底部（触发 `InsightsCard`/`BackupCard` 等全部卡片协程）、点「刷新备份列表」、切系统设置 App/Chrome/回 HOME 15 秒/多任务、4 次横竖屏旋转（含反向横屏）、深浅色切换、熄屏锁屏 25 秒再唤醒、用设置页填入不可达局域网地址（RFC 5737 文档测试地址 `192.0.2.254`）并点「保存设置」落盘后做超时压力下后台/切外部 App、再恢复空地址保存。
  - 结果 **29/29 断言通过**：PID 全程唯一不变（`21804`），`isForeground=true`、`crashCount=0`、`restartCount=0`；`recordLoop 开始` 新增 **0** 次、`stopCapture` **0** 次、`restartCapture` **0** 次，拾音暂停/恢复事件 **0** 次（界面始终显示 `会话 #1`）；PCM `dbg: chunks` 严格按 `+1500` 连续递增、相邻间隔最大 **48.04s**（正常节律 48.0s），后台与熄屏期间零漏拍；`FATAL EXCEPTION` / `Invalid URL host` / `no such table: speaker` 均为 **0**；PSS 约 400MB。
  - 另测手动对话（5 秒无语音结束/异常路径）结束后在同一进程内立即「从暂停恢复拾音，已重置 VAD」，采集自动续上、`recordLoop` 不重启。
  - 测试结束后模拟器已关闭，无残留进程释放宿主机内存。

## [0.1.11] — 2026-12-28

补齐「智能家居语料识别后的自动业务分流与投递」：日终终稿 → 本地 LLM + `smart_home` 词表分类 → 持久化 outbox 幂等投递到智能家居 AI 工作台的产品库或客户需求入口。默认关闭，向后兼容。

### 新增

- **自动分流开关 `DH_AUTO_DISPATCH`（默认 `0`）**：可在工作台「设置 → 业务联动」热开启或配置 `env.local`。
  只在日终 `pipeline` `final_pass=True` 完成并 `mark_final` 后入队一次（仅已 `processed=1` 的人声终稿段，不碰上传临时文本、不在增量轮重复触发）；
  `pipeline` 仅做毫秒级 `INSERT OR IGNORE` 写库并带异常保护，分类与投递由独立后台 worker 异步执行，不阻塞采集、ASR、清洗与日报。关闭时不入队、后台不扫表，行为与旧版一致。
- **业务分类**：复用现有 LLM（新增公开包装 `llm.chat_text`）与 `config.load_industry_terms("smart_home")` 行业词表，
  输出 `product`（产品/物料口述）/ `customer_need`（客户需求/待做方案）/ `other`（无需联动）与简短 `reason`、`title`。
  LLM 不可用或结果非约定 JSON 时保持 `status=pending`、`biz_type=pending`、原文完整保留且不投递，稍后重试分类。
- **持久化 outbox 表 `biz_dispatch`**（每租户 SQLite 库，自动建表，独立于手动推送表 `workbench_push`）：
  包含稳定 `ref`（`tenant:date:segId`）、`tenant`、`date`、`seg_id`、`biz_type`、`doc_type`、`status`（`pending/sent/failed/skipped`）、
  `job_id`、`order_id`、`draft_plan_id`、`retry_count`、`next_retry_at`、`lease_until`、`last_error`、`pushed_at`、完整 `text` 与 `reason` 等。
  `INSERT OR IGNORE` 原子占坑 + 租约占坑保证并发与重启后不重复投递；失败按指数退避（30s 起、封顶 1800s）重试，达 `DH_AUTO_DISPATCH_MAX_RETRY`（默认 5）次后停止自动重试并保留记录与原文供手动重试。
- **投递规则**：
  - `product`：复用工作台抽取转发（`workbench_push.push_transcript`），显式 `docType=product`，传 `title`、`text`、`ref`、`tenant`，并带 `X-Idempotency-Key: <ref>`，保存 `jobId`。
  - `customer_need`：调用工作台 `POST /api/orders/intake`（`rawInput`、`clientRequestId=<ref>`、`source=digital-human`，带 `Authorization Bearer`、`X-Tenant-Id`、`X-Idempotency-Key`），保存 `orderId` 与 `draftPlanId`；工作台返回 404 或失败记为 `failed` 并保留重试。
  - `other`：只记 `skipped`，不投递。
- **工作台「业务联动」页签与设置分组**：`/console` 新增「业务联动」页签查看分发记录、按状态/类型/关键字筛选、查看失败原因与完整原文、对 `pending/failed` 手动重试；
  「设置 → 业务联动」新增自动分流开关、重试上限、超时与工作台连接参数（热生效）。
- **控制台接口**：`GET /api/console/dispatch`、`POST /api/console/dispatch/retry`。

### 变更与兼容

- 手动 `POST /api/push/workbench` 原行为完全不变（`docType` 仍默认 `meeting`、本地 `ref` 幂等与撤销重试不变），仅新增可选请求头 `X-Idempotency-Key`（显式传入才透传给工作台）。
- 日志脱敏：分发日志与错误原因对 API Key 做掩码，不打印 Token 或完整租户列表；同时清理启动横幅中原先打印 Token 明文与租户列表的两行，以及 `tenants.py` 打印注册表列表的日志（改为只记数量）。
- 修复既有自检脚本 `server/tools/check_push_and_tts.py` 固定端口（8777/8790/8791 等）被本机其它进程占用导致的假失败，改为动态空闲端口分配，测试子进程改为无缓冲输出（`-u`）。
- 版本号 `0.1.10` → `0.1.11`（Android versionCode 156）。

### 验证

- Python 单元测试 `server/tests/test_biz_dispatch.py`（自带 `ThreadingHTTPServer` 假工作台，9 组场景）通过；全套 Python 单测与契约检查通过。
- 既有 `server/tools/check_push_and_tts.py` 自检 **37/37 通过**（手动推送、幂等、Hermes 中转/降级、TTS、假工作台隔离）。
- 隔离实例零 mock 端到端：假 LLM HTTP + 假工作台 HTTP 运行下，真实 `POST /api/done?final=1&force=1` 触发日终管线入队 → 后台 worker 分类投递：
  `product` 落 `sent` 且工作台仅收 1 次 `docType=product` 请求（带幂等头），`customer_need` 落 `sent` 且 `/api/orders/intake` 收 1 次并保存 `orderId/draftPlanId`，
  `other` 落 `skipped` 无请求，LLM 返回非 JSON 的段落保持 `pending` 原文不丢，未处理临时段不入队；对 `sent` 手动重试不增加请求；热关闭 `DH_AUTO_DISPATCH` 即时生效并写入 `env.local`。

## [0.1.10] — 2026-12-28

新增团队 OTA 远程推送升级：管理员在 Mac 工作台上传一次 APK，团队手机自动接收指令、下载、校验并提示安装，后续迭代无需电脑下载或 ADB。

### 新增

- **Mac 工作台「手机诊断」页新增「团队版本推送升级（OTA）」卡片**：上传 `.apk`（流式分块写盘并实时显示上传进度），
  服务端直接解析二进制 `AndroidManifest.xml` 读取真实 `versionCode/versionName`，流式计算 SHA256；支持推送总开关、
  下载校验后自动提示开关、按 `install_key` 指定部分团队设备或全体推送、随时暂停撤回（不删包）。
- **手机端自动下载与安装提示（`AppUpdater`）**：
  - 两种接收通道：每 30 秒遥测心跳响应直接携带 `update` 指令（最快 30 秒收到），以及打开 App / 周期上传 Worker 时主动调用检查接口。
  - 下载走既有 Bearer Token 鉴权通道（局域网或外网中转），支持 HTTP `Range` 断点续传（中断保留 `.part` 下次接着下）与本地完整包复用。
  - 下载后先做 **SHA256 校验**，再做 **APK 签名证书与当前安装包证书一致性校验**，任一不符立即删除文件并上报失败事件，绝不调起安装。
  - 流量控制沿用「移动网络下也上传」开关：关闭且处于计费网络时挂起为「等待 Wi-Fi」；同一版本 30 分钟内不重复主动提醒。
  - 安装调起：App 在前台时直接打开系统安装框；在后台时发高优先级通知（点通知即可打开安装框，符合安卓后台 Activity 限制）。
  - 团队手机非 root 场景下，安卓系统强制要求的最后一步「安装」确认由成员在手机上点击一次完成。
- **新接口**：`POST /api/phone/app-update/check`、`GET /api/phone/app-update/check`、`GET /api/phone/app-update/download`（支持 Range）、
  `POST /api/console/phone/update/publish`、`POST /api/console/phone/update/rollout`、`GET /api/console/phone/update/status`。
- **存储与资源约束**：OTA 包按租户存放在数据目录 `ota/<tenant>/`（非静态裸目录，鉴权下载），每租户最多保留最近 2 个 APK 安装包；
  手机端仅保留当前目标版本安装包；上传与下载均分块流式处理，不把整包读进内存。
- Android 清单新增 `REQUEST_INSTALL_PACKAGES` 权限与 `files-path`（`updates/`）FileProvider 白名单。
- 版本号 `0.1.9` → `0.1.10`（Android versionCode 155）。

### 验证

- Python 单测 73 项全部通过（含 AXML 解析、Range、推送定向与遥测携带指令）；Kotlin JVM 单测 5 项全部通过（含 OTA 冷却/流量/断点动作决策与 KWS 词表校验）。
- 隔离实例集成实测：上传 318 MB APK（解析版本 155/0.1.10、SHA256 匹配）→ 版本 154 设备遥测收到指令而 155 设备不收 →
  Range 206 分片字节与源文件完全一致、越界返回 416、无 Token 返回 401 → 全量流式下载 SHA256 一致 → 关闭开关后停止下发且保留安装包。
- 「手机诊断」页含 OTA 卡片与手机卡片的截图目检通过；APK 内昵称、内网 IP、个人路径扫描 0 命中。

## [0.1.9] — 2026-12-28

安装包模型去重（消除约 35 MiB 重复分片）、个人昵称与局域网地址脱敏，并调整个人唤醒词的本地配置方式。

### 移除

- **个人昵称不再硬编码进开源代码与安装包**：移除内置默认个人昵称唤醒词及其同音变体表、`assets/kws/keywords.txt` 中的个人昵称
  以及代码注释、界面文案、文档示例里的个人昵称与真实声纹余弦数值；相关示例统一改用公开品牌词或通用占位（如「昵称A」）。
- 清理历史公开提交中的个人唤醒词组与本地局域网默认 IP：公开仓库以单个干净提交发布并重建，旧提交与旧 Release 不再保留。

### 变更

- **声纹模型分片移出打包目录**：11 个 `speaker_ecapa.onnx.b64part*` 从 `app/app/src/main/assets/speaker/` 移到 `tools/model-parts/speaker/`，
  `tools/restore-speaker-model.sh` 改为从该目录读取并输出还原后的 `.onnx` 到 `assets/speaker/`。旧目录此前把模型与分片**同时打进 APK**
  （白白多出约 38 MB 的 base64/原始分片）。另加 `packaging.resources.excludes` 排除 `**/*.b64part*` 与 `preBuild` 模型存在性检查。
- **release APK 默认服务端地址固定为空**：`BuildConfig.DEFAULT_MAC_HOST` 在 release 构建不再读取本地 `dh.properties`，
  避免把构建机的内网 IP 编译进发布包；用户首次安装后在设置页填写服务端地址即可。
- **默认唤醒词与本地 KWS 词表**：`WakeWords.DEFAULT` 改为公开品牌词 `亖米`，`kws/keywords.txt` 对应更新（token 通过
  `validateKeywords` 规则与 JVM 单测校验）。追加个人唤醒词仍可在手机「设置 → 唤醒词」中配置（存手机本地 DataStore）。
- **本地个人别名组环境配置**：服务端 `TALK_ALIAS_GROUPS` 支持 `DH_TALK_ALIAS_GROUPS_JSON`（JSON 对象，合并自定义昵称与同音变体），
  供使用者在本地 `env.local`（不入库）中配置个人昵称；`SELF_ALIASES` 继续由本地 `DH_SELF_ALIASES` 控制。
- 版本号 `0.1.8` → `0.1.9`（Android versionCode 154）。

### 验证

- 新增 JVM 单测后共 4 项通过；Python 单测 70 项通过；release 构建、R8 与 lintVital 通过。
- 新 APK（arm64）内 0 个 `b64part` 文件，`speaker_ecapa.onnx` 仅一份且 SHA256 匹配基准值；APK 由约 353 MiB 降至约 318 MiB。
- 解包 APK 对全部内部文件做字节级扫描：个人昵称/姓名、本机用户名与目录、内网 IP、公网服务器地址、内部域名均为 0 命中；
  签名证书 DN 不含个人姓名。

## [0.1.8] — 2026-12-28

修复后台长时间无段落产出、本机稿被旧稿覆盖与短句/远场说话人丢失问题，新增不依赖 ADB 的手机远程诊断与日志回传。

### 修复

- **后台 20~30 分钟无新段（打开 App 后恢复）**：
  - 拾音暂停（回放、播报、触发暂停、用户暂停）进入时先冲刷 VAD 与合并缓冲尾段落盘，避免暂停前正在说的话被丢弃；
    恢复拾音时重建 VAD 实例，避免 Silero RNN 隐状态跨非连续音频间隙续算导致后续切不出段。
  - 新增系统麦克风静音监测：`AudioRecordingCallback.isClientSilenced`（API 29+）与持续全零 PCM 检测；
    持续静音超过 60 秒自动重建 `AudioRecord`（5 分钟冷却），并把事件记入 `service_event`。
  - 修复 VAD 定期重建标志 `nextVadRecycleAt` 置 0 后不再排期的问题；改为仅在非说话静音边界重建并按 2 小时周期循环。
  - `GuardService` 自检不再因 `triggerUp == false` 跳过已在运行采集的健康检查；新增 20 秒无音频帧读数卡死重启（2 分钟冷却）、
    `triggerUp=true` 与 `triggerPaused=true` 不一致收敛、以及 `playingBack` 卡死超 120 秒自动复位。
  - 前台化被系统拒绝（`CAPTURE_BLOCKED`）时也触发遥测上报，服务端能直接看到后台受阻记录。
- **「重新打开后数据又正常了」显示回退**：
  - 上传段可携带手机本地 ASR 临时文本与说话人线索（`X-Local-Text` / `X-Local-Speaker`），未处理段（`processed=0`）先展示临时稿；
    `/api/report/{date}` 的 `raw_transcript` 改用 `pipeline.render_raw` 实时汇总库内已有文本，窗口外不再返回缺段的旧稿。
  - Mac 正式管线处理后仍以其结果为准（`processed=1` 的文本不被临时稿覆盖）。
  - 手机端 `DailyUploadWorker` 与 `syncReportNow` 改为合并保护：不再用更短的旧稿或空 `clean/summary` 覆盖本机非空内容；
    日报页在本地有已转写段但报表原始稿不全时用本地段兜底。
  - `pendingUpload` 改为按起始时间正序上传，上传 Worker 每轮最多做 3 轮排干，减少新段压到下个周期才传。
- **说话人遗漏与 30 秒切分时间轴**：
  - 连续讲话仍按 VAD `maxSpeechDuration = 30s` 切段；段起点改用 `SpeechSegment.start` 采样下标换算，替代「落盘时刻−段长」。
  - 最短落盘段从 2.2s 调整为 0.8s（合并缓冲凑够 1.5s 即落盘，静音超 2.5s 超时落盘），合并间隔上限调整为 3.5s；
    段平均电平门槛从 200 下调到 90（约 -51 dBFS），减少短应答与远场/轻声说话人被端侧过滤丢弃的情况。
  - `speechRatio` 按段内非静音子窗占比计算，不再固定写 1.0。

### 新增（手机远程诊断，无需手机在电脑旁）

- `POST /api/phone/telemetry`（Bearer 鉴权）：手机每 30 秒经局域网或外网中转上报一次状态快照与 `service_event` 增量日志，
  服务端返回 `acked_event_id` 确认水位；事件按 `(install_key, client_event_id)` 幂等去重，每台设备服务端保留最近 2000 条、
  手机本地同样裁剪到 2000 条。本机（LOCAL）模式下不上报，事件内容不含语音文本。
- `GET /api/console/phone/diagnostics`：返回各设备最新状态、异常判定（静音/无音频帧/心跳中断/未加电池白名单等）、
  近 24 小时段级时间轴空窗（相邻段间隔超阈值，默认 10 分钟）与远程日志列表。
- 工作台 `/console` 新增「手机诊断」页签（Mac 菜单栏「工作台」与浏览器打开均可用），支持按设备与关键字筛选、每 10 秒自动刷新。
- 版本号 `0.1.7` → `0.1.8`（Android versionCode 153）。

### 验证

- Python 单测 70 项通过；新增 Kotlin JVM 单测 `CaptureLogicTest` 3 项通过；Android release 构建与 R8/lintVital 通过。
- 隔离实例集成测试：临时文本窗口外即时入原始稿、遥测幂等去重与 401 鉴权、40 分钟空窗识别全部通过；控制台「手机诊断」页截图目检通过。
- Mac 本机服务升级 `0.1.8` 后 `uploaded_segment` 记录数不变，`phone_status` / `phone_event` 自动建表成功，本地与中转健康检查均为 `0.1.8`。

## [0.1.7] — 2026-12-26

二次脱敏与措辞收敛：清理变更日志与文档中残留的实验阶段信息、旧模型名称及绝对化表述。

### 变更

- `CHANGELOG.md`：移除已撤出的 3D 数字人实验细节（实验过程与素材记录、旧内部模型名）、
  历史提交元数据记录与旧标签名。
- `server/README.md`：移除未注口径的样本评测百分比与绝对化宣传用语。
- 代码注释与界面文案：清理旧模型代号与绝对化措辞。
- `.gitignore` 补充本地运行文件（`server/pid`）；确定运行时清洗 prompt 属应用运行资源，予以保留。
- `README.md`、`docs/ARCHITECTURE.md` 的版本号与发布说明同步至 `0.1.7`。
- 版本号 `0.1.6` → `0.1.7`（Android versionCode 152）。
- 公开仓库再次以单提交发布并重建远端仓库，旧提交对象不可访问。

### 验证

- `tools/check-version.sh` 全端一致；单元测试通过；Android release 与 macOS 壳构建通过。
- 敏感词与措辞扫描 0 命中；旧提交 / 旧标签 / 旧 Release 逐项复核 404。

## [0.1.6] — 2026-12-26

公开仓库内容收敛与脱敏：仅保留产品运行代码、安装部署与使用文档，移出训练/评测工具链与内部开发文档。

### 移除

- 训练脚本、提示词、Windows 训练工程与数据评测工具目录（`lora/`、`training-windows/`、`tools/training/`）。
- 内部开发与验证文档 7 篇（训练指南、模型选型、内部验证记录、3D 方案等），公开仓库不再提供。

### 变更

- 运行时清洗 prompt 改为静态资源 `app/app/src/main/assets/clean_strong_v1.txt`，Android 构建不再依赖训练目录。
- 重写 `README.md`、`docs/deployment.md`、`docs/ARCHITECTURE.md` 为面向使用者的公开文档：移除开发机路径、
  内部端口与设备标识、未验证百分比与绝对化宣传用语，并新增 FAQ 与部署后自检说明。
- 明确声明：**本仓库不提供训练脚本、训练数据或模型权重，使用者可使用自己的数据另行训练。**
- 公开仓库历史收敛为单个干净提交，旧提交、旧标签与旧 Release 一并清理。
- 版本号 `0.1.5` → `0.1.6`（Android versionCode 151）。

### 验证

- `tools/check-version.sh` 全端一致；`server/tests` 全部通过；Android release 构建通过。
- 脱敏扫描：公开文件无本机绝对路径、内网地址、密钥、个人资产；仓库内无训练脚本、训练数据或模型权重。

## [0.1.5] — 2026-12-24

撤出早期 3D 数字人实验模块与相关依赖，回到语音采集与本地助手主线。

### 移除

- 移除 3D 数字人实验的界面挂载、设置开关、渲染依赖与静态资源，Android JVM target 恢复为 17。
- 相关实验记录与个人素材不入公开仓库；0.1.0–0.1.4 为已撤出的实验阶段，不再保留详情。

## [0.0.28] — 2026-12-23

修复长音频转写把手机原生堆撑到 ~1GB 的根因（0.0.26 的固定 100 次回收不够），并随包部署 0.0.27 的 OpenAI 兼容 ASR 端点。

### 修复

- **长音频按次回收 ASR / 声纹引擎**：实测 0.0.28 安装后 4 个 27–39s 合并段就把
  Native Heap Alloc 推到 1.0GB（PSS 955MB）；4s 短段压测不涨。根因是长音频撑大
  ORT arena 且按次常驻。`AsrEngine.transcribe` 对 >12s 音频标 `recycleDue`；
  `LocalPipeline.withAsr` 在「长音频 / 满 100 次 / Native >600MB」时关闭并置空引擎；
  `VoiceprintEngine.embed` 对 >12s 音频或满 20 次或 Native >600MB 释放提取器
  （`@Synchronized` 防并发释放），下一次按需重载。
- **实测**：30s 音频走本机 `/api/v1/asr/transcribe`：`ASR 引擎重建（长音频>12s）: native 413MB → 53MB`，
  下一次短段重载 1.4s 正常；新增调试自检 `POST /api/v1/voiceprint/selftest`（Bearer/X-API-Key 鉴权），
  30s 音频实测 `声纹引擎重建（长音频>12s）: native 616MB → 310MB`；满 20 次短音频回收
  `427MB → 311MB`。真实采集日志 19:10:17 也出现 `声纹引擎重建（长音频>12s）: native 356MB → 50MB`。
  装后稳态整机 PSS 0.42–0.55GB、Swap≈0（修复前 7 分钟即到 0.96GB / Native 1.0GB）。
- **LAN 模式不再空转本机清洗**：`CaptureService` 收到新段后仅在 `mode=LOCAL` 才触发
  本机 cleanBatch；Mac 重启期间 capability 回退 PHONE 时，不再每段打「待清洗 N 段」日志。
- **OpenAI 兼容 ASR 端点随 0.0.28 包上线**：Mac 服务 `/v1/health` 返回 0.0.28；
  本机与经外网中转的 `/v1/audio/transcriptions` 均实测 200 返回相同文本，无鉴权 401；
  首次冷启约 35s（模型子进程拉起），热请求约 1.2s。
- **运维复核**：外网中转链路稳定；Mac 重启期间手机自动切 `viaRelay=true` 成功上报，
  恢复后自动切回局域网；DB `integrity_check=ok`；66 tests OK。

## [0.0.27] — 2026-12-23

### 新增

- **OpenAI 兼容 ASR 端点**：服务端新增 `POST /v1/audio/transcriptions`（兼容
  `/audio/transcriptions`）与免鉴权探活 `GET /v1/health`、`GET /health`，供
  open-smart-space 等上游平台按 OpenAI Audio Transcriptions 协议对接本地 ASR。
  鉴权复用 DH 配对 Token；非 16k 单声道 WAV 经 ffmpeg / afconvert 转码归一；
  单请求上限 30MB；转写阻塞调用放入线程池，失败返回明确 JSON 错误而非裸栈。

## [0.0.26] — 2026-12-23

修复手机内存高水位、运行模式与实际上传路径不一致、通知文案误报，并恢复远端外网中转。

### 修复

- **手机 ASR 原生内存周期回收**：0.0.25 采集进程运行 22h 后 Native Heap Alloc 1.07GB
  （换出 1.02GB、PSS 1.16GB）。`LocalPipeline.withAsr` 每完成 100 次转写关闭并重建
  `OfflineRecognizer`，下次转写按需重载（实测 1.3s 异步完成，不阻塞录音循环）。
  日志实测 `ASR 周期重建（100 段）: native 331MB → 58MB`，重载后 332MB；
  重装 0.0.26 后整机 PSS 从 1.16GB 降到 0.46GB、Swap 1.02GB → 0。
- **运行模式与实际路由对齐**：
  - `DailyUploadWorker` 增加模式门禁：`LOCAL` 模式不再上传到 Mac，`LAN` 才上传。
  - 设置页旧「运行模式 本机/局域网 Mac」改为真实生效的「算力模式」（自动 / 仅本机 / 优先 Mac），
    绑定 `computeMode` 并在保存时传入、立即失效 `ComputeTierCache`；Mac 专用卡片按
    `computeMode != PHONE` 显示。
  - `/api/v1/settings` POST 支持 `mode` / `computeMode` 写入（白名单校验），便于脚本配置。
  - 当前手机已由 `LOCAL` 切到 `LAN`，与 Mac 清洗的实际路径一致。
- **前台通知文案**：长时间无新段不再显示易误解的「已 690 分钟无新段」，改为「（静默中）」。
- **外网中转恢复**：中转客户端 LaunchAgent 缺失，且启动脚本按进程名判断存活时会与并存的
  其他 frpc 实例混淆，导致本服务的中转从未启动。已改为按本配置路径匹配并重新安装
  LaunchAgent，链路恢复，公网 HTTPS 调 `/api/health` 返回 `{"ok":true}`。

## [0.0.25] — 2026-12-22

修复手机首页「待处理」计数在 SERVER 档位下只涨不降的假警报。

### 修复

- **计数口径错误**：`AppViewModel.pendingCount` 与 `/api/v1/settings` 的 `pending_count`
  原用 `unprocessedCount(24h)`，条件为 `text='' OR cleaned=''`。但 SERVER 档位下清洗由 Mac
  完成，手机本地 `cleaned` 永远不会被回写，于是每一段已上传的语音都被算作待处理——
  实测 496 段全部 `SYNCED`、`text` 非空、`cleaned` 为空，数字随采集持续上涨；而 Mac 侧
  12-21 的 492 段早已全部处理完。
- **统一口径**：`Endpoints.kt` 新增 `pendingWorkCount(context)`：SERVER 档返回
  `pendingUploadCount()`（未上传段），PHONE 档返回 `unprocessedCount(24h)`（未转写/未清洗）；
  首页 `pendingCount` 与 `/api/v1/settings` 均改用它，避免两处漂移。
- **实测**：手机 0.0.25（versionCode 141）装机后 `/api/v1/settings` `pending_count=0`，
  界面 uiautomator dump 为「已处理完 / 待处理 0 段」；`sync/status` 仍 `reachable=true,
  pendingSegments=0`。Mac 0.0.25 对 12-22 的 28 段强制补跑：27 段待处理 → 0，
  报告 raw 1124 / clean 1182 / summary 977。单测 56 项通过。
- **状态文案消除误解**：本地 MLX 模型只在处理时拉起、空闲即退出，原来 Mac 概览显示
  「未就绪 · 总结与干净稿会为空」、Web 控制台显示「不可用」，容易被误认为清洗没工作。
  `/api/console/state` 新增 `llm_configured`，界面改为「已就绪」或「按需启动 · 处理时自动拉起，
  空闲自动释放」；未配置模型才提示「未配置」。
- **声纹匹配修复（本人专属阈值）**：新增 `DH_SELF_VOICEPRINT_THRESHOLD`（默认 **0.48**），
  本人判定取「注册 voiceprint + 本人别名锚点」最高分，其他人/具名角色仍用 0.6 且分数更高时优先；
  `cluster_speakers()` 与 `identify()` 共用 `_match_identity()`。
  根因：2–5s 手机短音频本人相似度 0.49–0.74，0.6 阈值会把本人漏给匿名簇（越拆越多）。
  用 12-22 的 27 段真实音频验证：归本人 **23→26/27**，唯一真他人（0.211）仍匿名；新增 3 项单测（**59 tests OK**）。
  Mac 0.0.25 包重建安装并验证。历史 1613 个匿名簇未自动归并。
- **公开文档脱敏补漏**（2026-12-22）：移除测试机序列号；把验证/部署/ASR 文档中的真实录音
  示例句替换为合成占位句（仅保留 A/B 差异结论）；具名示例中的真实姓氏改为通用「同事甲」；
  server README 的实测引用改为不含原句的描述。同步重写全部历史提交中的同源文档并强制更新远端。

## [0.0.24] — 2026-12-22

修复终稿清理竞态导致「终稿轮期间新上传段丢转写」的数据完整性 bug，并恢复本周受影响段。

### 修复

- **终稿清理只删已处理段的 wav**：`store.cleanup_audio_files()` 原来按日期删全部 wav
  （包括 `processed=0` 新段）；终稿轮运行期间手机继续上传的段会在随后增量轮「缺文件」。
  现只清理 `processed=1` 的 wav / path，未处理段音频保留。
- **缺音频不再静默置空**：`pipeline` 找不到音频文件时不再 `mark_segment_processed("")`，
  改为保留 pending 并 WARNING，等待后续轮次补处理。
- 新增回归测试 `FinalCleanupKeepsUnprocessed`（**56 tests OK**）。

### 新增 / 恢复

- 手机端实现契约 API-5：`GET /api/v1/audio/{date}/{id}` 返回原始 WAV（只读本机仍保留的
  filePath；已清理/日期不匹配返回 404）。用于丢音频段的补录与排障。
- **恢复 12-17/18/21 共 173 段音频与转写**：从手机取回原始 wav → 经 `/api/upload` 重传，
  重跑管线。173 段中 171 段恢复文本，2 段被音频分类正确判为非人声（12-18 另 1 段原非人声）。
  补录后 12-17 raw 25,619→29,637 / clean 25,673→29,370 / summary 7,183→8,201；
  12-18 raw 23,266→24,951 / clean 23,447→24,268 / summary 11,283→12,254；
  12-21 raw 24,524→30,384 / clean 24,175→29,523 / summary 6,688→8,045。
  12-21 20:09–20:18 的 25 段待处理也已补跑，本周待处理段归零、空文本人声段归零。
- 12-22 09:19 首段已采到并处理，报告 raw 35 / clean 36 / summary 149（今日进行中）。

### 排查记录

- 手机 0.0.23 运行 20 小时后 PSS 1.09GB / Native Heap 1.06GB（约 995MB 在 swap，RSS 225MB）；
  多次 33s ASR 压测 Heap 大小稳定不增（1,095,860KB），重启后 0.0.24 新进程 Native Heap
  352MB / PSS 451MB；服务端 ASR/Speaker/VAD Python 循环无泄漏。作为观察项保留。
- 版本 0.0.24（Android versionCode 140）双端已安装；Mac 空闲 47MB+51MB，无模型残留。

### 合规复核

- 复核确认代码/文档无真实姓名、手机号、内网地址、设备标识、个人目录或密钥（单元测试仅使用测试假值）。
- 提交元数据脱敏：历史提交作者/提交者统一为 `symi-daguo <symi-daguo@users.noreply.github.com>`。
- `NOTICE.md` 补明：唤醒词 KWS 模型版本为 `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`
  （模型卡 Apache-2.0，训练数据 WenetSpeech L 页面标注仅限非商业用途）、应用图标为自制母版；
  README 技术栈表同步至 2026-12-21 最新基线（Kotlin 2.5.0 / Compose BOM 2026.12.00 /
  Ktor 3.6.3 / sherpa-onnx 2.0.4 / FastAPI 0.168.3）。

## [0.0.23] — 2026-12-21

对齐《开源配套项目迭代建议与 Agent 学习手册 v1.0》适用于本仓库的通用红线
（契约一致性、脱敏回归、版本单一来源），不新增多余文档与依赖。

### 新增

- **契约一致性自检** `server/tests/test_contract.py`：
  - `skills/digital-human/SKILL.md` 声明的 `/api/agent/*` 端点与 `agent_api.py`
    实际路由逐一对齐；上限（200/100）、`since`/`next_since` 与代码一致；
  - `agent_api.py` 只允许 GET、除 `/health` 外全部 `_check_agent_auth`、日期校验、
    租户解析；坏 Token 401、未知租户 403；
  - `dsh-plugin`：manifest 命令、`index.js` 注册名、README 用法、包版本一致；
    `/api/v1/report|search|segments` 与手机 `LocalApiServer.kt` 路由对齐；
    `engines.node >= 24`、密钥仅取环境变量；
  - `tools/check-version.sh` 各版本文件一致；公开文档 / 插件文案禁用内网 IP、
    个人目录、手机号与令牌形态扫描（仅豁免文档注明「测试假号」的 13900000000）。
- **脱敏规则补全**（`server/app/redact.py`）：新增 `ipv4`（内网/服务器地址）、
  `device_id`（DID / SN / 家庭 ID / home_id / device_id 键值）、`device_name`
  （设备名/房间名键值）三类；分类标签同步。注入设备名、DID、家庭 ID、网络地址、
  手机号、token、口述密码的联合样本回归（`test_core.py`）全部零明文。

### 验证

- 单测 **55 tests OK**（新增 9 项：1 项脱敏注入 + 8 项契约/版本/文档脱敏）。
- 版本 0.0.23（Android versionCode 139、Mac 包、仓库 VERSION 一致）；Mac 服务
  0.0.23 安装后 `/api/agent/health` 返回 `ok=true, version=0.0.23`，无 Token 401、
  正常 Token 200、未知租户 403；手机 0.0.23 已装机并单采集循环运行正常。

## [0.0.22] — 2026-12-21

修复清洗提示词被行业术语提示压制、以及技术栈升级到 2026-12 最新稳定版。

### 修复

- **清洗几乎不生效的根因**：`clean_system()` 拼接了 `_industry_hint()`，其结尾
  「只改这几类…其余一律原样保留」盖过清洗指令，4B 模型对长技术指令整行照抄。
  实测真实片段 1027 字 → 带提示 1024 字（语气词仅 7→4 个「啊」、16 个「然后」全留），
  去掉提示后同一片段 → 895 字（语气词全清）；另一片段 1086 → 814 字。现清洗提示词
  不再拼接行业 hint，同音纠错继续由确定性 `apply_industry_fixes()` 负责；行业词表
  仍保留给要点/总结提示词。并补充「即使较长技术指令也逐字删除语气词」。
- 新增回归测试 `CleanPromptSeparation`（共 **46 tests OK**）。

### 技术栈升级（2026-12-21 联网核对最新稳定版）

- **Android**：Kotlin 2.4.21→2.5.0、KSP 2.3.15→2.3.16、Ktor 3.3.0→3.6.3（改走版本目录）、
  Compose BOM 2026.09.00→2026.12.00、activity-compose 1.13.0→1.13.1、
  lifecycle 2.11.0→2.11.1、core-ktx 1.19.1→1.20.0、datastore 1.2.1→1.3.0、
  okhttp 5.5.0→5.5.1、kotlinx-serialization 1.12.0→1.13.0；
  compileSdk 37 → 37.2（Compose BOM 2026.12 要求 API 37.1+，AGP 9.5 小版本 DSL）。
  `sherpa-onnx-android.aar` 1.13.6→**2.0.4**（官方 12-09 发布，含 Qwen3-ASR 支持）。
- **Mac 服务端**：sherpa-onnx 1.13.8→**2.0.4**（`audio_tagging` 兼容 2.x 简化构造签名），
  fastapi 0.165.1→0.168.3、starlette 1.10.0→1.11.2、uvicorn 0.55.0→0.58.0、
  mlx-audio 0.6.9→0.6.12、cryptography 50.0.2→51.0.1、huggingface-hub 2.5.0→2.8.0；
  mlx-lm 0.32.2、pydantic 2.14.4、numpy 2.5.5 已是最新。
- 手机 0.0.22（versionCode 138）已装机：单采集循环、VAD 正常、PSS 399MB / CPU 15.2%
  单核；Mac 0.0.22 已安装并实测分类/ASR/声纹正常、空闲回收仍有效。

## [0.0.21] — 2026-12-20

修复 Mac 服务端流水线模型加载后常驻约 1GB、空闲不回落的问题。

### 修复

- **流水线模型改为按需子进程**：音频分类（约 250MB 权重）、ASR（SenseVoice / FunASR-Nano）、
  声纹提取器统一放入独立 `model_worker` 子进程，`model_rpc` 按需拉起；管线空闲且静默
  `DH_MODEL_IDLE_SEC`（默认 180 秒）后整进程退出，由系统整块回收。根因：sherpa-onnx
  会话销毁后 RSS 不归还（实测加载到 1066MB、进程内释放后仍 870MB，反复加载继续上涨）。
- **故障回退与行业切换**：子进程初始化/调用失败自动回退进程内实现，管线不断；ASR 请求携带
  当前 `ASR_HOTWORDS` / `ASR_PROMPT`，热词变化时子进程自动重建识别器。
- 实测：父进程 RSS 42–44MB 恒定；子进程峰值约 1.07GB，空闲关闭后 0 残留，再次转写冷启约
  1.05 秒且结果一致。新增 3 项空闲回收单测（共 **40 tests OK**）。
- **MLX 就绪探测绕过卡死**：实测 `mlx_lm.server` 的 `/v1/models` 会在服务进程内卡在
  `huggingface_hub.scan_cache_dir` 的锁上（返回 200 头后无正文），使 `wait_ready` 误判
  LLM 不可用并产出 raw-only 日报。本地 mlx 后端改走根路径 `/health` + 真实 chat 探测，
  跳过 `/models`。
- **算力声明不再随 LLM 空闲漂移**：`/api/capability` 的 `tier` 改为 `llm.reachable() or
  llm.configured()`（配置了模型文件/云端 key 即算 compute，`ready` 仍如实反映进程是否在跑）；
  本地 mlx 的 `reachable()` 改走根 `/health`。修复窗口外手机 AUTO 误判 storage、每小时尝试
  本机清洗并连 127.0.0.1:1239 失败的问题。
- **手机本地 LLM 未启动不烧重试**：`LocalApiServer.cleanBatch` 在 `tier == PHONE` 且
  `LlmBridge.isAlive()` 为假时跳过本批、不累加 `cleanAttempts`，避免每段失败 3 次后被永久跳过。
- **修复双采集循环竞态**：`CaptureService.startCapture` 在主线程同步置 `captureRunning=true`
  后才启动协程；原来连续两次 `onStartCommand` 会各起一个 `recordLoop`（实测两个 AudioRecord
  同时跑、CPU 16%→32%、PSS 多约 165MB）。
- 测试合计 **45 tests OK**（新增算力声明 / MLX 健康探测 / capability 等 4 项）。
- README、`docs/ARCHITECTURE.md`、`docs/thermal-safety.md` 同步；
  清理仓库内无效缓存文件（`.DS_Store` / `.pytest_cache` / `__pycache__`）。

## [0.0.20] — 2026-12-17

FunASR-Nano 终稿模型初始化防护补全。

### 修复

- **缺少 `merges.txt` 同样会杀进程**：实测 sherpa-onnx 的 FunASR-Nano tokenizer 初始化
  在 `Qwen3-0.6B/merges.txt` 缺失时也会 C++ `exit(255)`；调用前校验补上 `merges.txt`，
  缺任一 tokenizer 文件即告警并安全降级保留增量转写；补充对应单元测试（37 项）。
- README 与 `docs/deployment.md` 同步注明 `vocab.json` 与 `merges.txt` 均为必需。

## [0.0.19] — 2026-12-17

运行日志、采集同步、清洗准确性与交互逻辑的全量审查修复。

### 修复

- **Android 17 后台拉 DSH 刷屏**：`TalkController` 自动模式只在本地唤醒词命中后才尝试
  打开 DeepSeek Harness Go，并加 15 秒限频；App 在后台时不再直接 `startActivity`
  （Android 17 会 `Background activity launch blocked!` 且不抛异常），改为发送可点击通知，
  手动点击「对话」仍直接拉起；同时修正旧实现误报「已打开」的问题
- **LOCAL 模式上传竞态丢段**：上传待办改为只看 `uploadedAt` 是否为空，不再只看
  `status=PENDING`；本地清洗先完成后状态变为 `PROCESSED` 的段也会补传。修复 2026-12-16
  手机 1391 段中 314 段（约 35 分钟音频）漏传 Mac、两端日报不一致的问题；
  `markSynced` 不再把 `PROCESSED` 降级回 `SYNCED`，`/api/v1/sync/status` 的待传数同步修正
- **本机模式保留期清理失效**：`RetentionWorker` 与 LRU 改用 `purgeableBefore`
  （已上传到期，或已本机清洗 `PROCESSED` 且录制到期），修复本机模式音频永远不被清理、
  长期占满存储的问题；文字与清洗稿仍长期保留
- **日终 final 请求被丢弃**：`pipeline.trigger` 到自动补跑上限时，排队中的 `final_pass`
  额外放行一轮，不再整体 drop；`final_pass` 即使没有新段/关闭重转也会执行清理并
  `mark_final`，避免 `final_at=0`、音频不回收与终稿总结缺失
- **总结时间块缓存**：`daily_summary` 的每块概括按 prompt+文本哈希落盘缓存，只缓存
  非空结果；避免多轮收尾重复计算全部时间块导致单轮数分钟与超时
- **日志降噪**：`pipeline.trigger` 窗口外 deferred 日志按 key 每 10 分钟最多一条；
  声纹大簇跳过日志由每簇一条 WARNING 改为集合变化时一条 INFO

- **上传段号复用导致旧转写错配**：手机重建本地库后段号从 1 重新发号，与服务端历史
  段号撞车，服务端旧「重传保护」会保留旧文本、只覆盖新音频，实测 2026-12-16/17 日报
  把旧转写错配到新录音（12-16 平均 99 字符/段、650 段 >10 字符/秒）。修复：
  手机端改用 DataStore 持久单调段号（`SettingsStore.allocateSegmentId`，清库后不回退）；
  服务端上传时若已有行日期不同或音频字节变化，清空旧转写并重新 ASR；同日同字节仍保留
  已清洗结果，避免重复计算
- **待传队列整行查询撑爆 CursorWindow**：`pendingUpload()` 改为只查 6 列最小投影、
  按开始时间倒序分批（每批 100），待传数改用 `COUNT(*)`；新增 v8→v9 迁移与
  `uploadEnabled` 字段：升级前未上传且早于昨天 00:00 的遗留段不再灌入 Mac，
  昨天+今天及之后新录段仍会自动补传，`requeue` 可显式重新开放
- **无变化补标轮重复算总结**：原始转写未变化且非 final 轮时沿用既有干净稿/总结，
  只补说话人角色；避免每次 roleless 补标都白跑数分钟 LLM 总结
- **final 轮补齐与调度**：`_plan_next_round()` 在自动补跑达上限时仍保留未执行的
  final 轮；无新段但 final_pass 时不再早退为「no new segments」

- **FunASR-Nano 模型缺文件导致日终轮杀进程**：实测 `Qwen3-0.6B/vocab.json` 缺失时
  sherpa-onnx 在 C++ 层直接 `exit(255)`，整个服务进程退出、final 轮中断。现在加载前
  校验 `vocab.json`，缺失时记录一次告警并安全降级为保留增量转写，不再崩溃
- **roleless 补标范围收敛**：只对 `processed=1` 的已转写段做声纹补标，避免积压时把
  尚未转写的段提前送去聚类、每轮空耗大量声纹计算；同时单轮转写上限支持
  `DH_MAX_SEGS_PER_ROUND` 环境变量（默认仍 120，仅数据修复时临时调大）
- **无变化补标轮跳过 LLM**：原始稿未变化且非 final 时沿用既有干净稿/总结

### 测试

- 新增回归测试（共 36 项通过）：final 保留/final_pass 无新段落终稿、总结块缓存命中与
  prompt 失效、上传日期/音频变化重置旧转写、已有行探测、分段上传与清理条件、FunASR-Nano 缺 vocab.json 安全降级
- 真机与 Mac 验收已完成（内部记录）。

## [0.0.18] — 2026-12-16

长期运行稳定性 + 跨平台构建工具链升级。

### 修复

- **Mac 壳停止/重启清场精确化**：不再用 `pkill -f "Contents/Resources/server/run.py"`
  与 `pkill -f "mlx_lm.server"` 全局匹配（会误杀用户手动起的其它 mlx / llama-server）；
  改为按本应用监听端口检查监听进程、逐项校验命令行，模型只认本应用 pid 文件或带本应用
  数据/模型目录的进程，先 SIGTERM 等待再按需 SIGKILL
- **本地文字模型生命周期统一归服务端**：移除 Mac Swift 壳重复拉起 mlx-lm 的旧路径
  （该路径直写 `logs/llm.log` 绕过轮转）；所有本地后端均由服务端 spawn，日志统一走
  `RotatingFileHandler(20MB × 5)`
- **切换云端/外部后端时释放本地模型**：`llm.reconcile_backend()` 不再在云端模式直接
  return，会按 pid 文件/内存句柄回收此前托管的 mlx；工作台保存 LLM/窗口配置后立即
  reconcile，不再等下一轮 60s 守护；窗口外不误杀非本模块托管的外部后端
- **停止前校验进程归属**：按 pid 停止前用 `ps`/`tasklist` 确认确为 `mlx_lm.server` /
  `llama-server` / `run-llm.sh`，降低 pid 复用误杀风险；服务端优雅退出时在 lifespan
  回收自己托管的模型进程，释放 3~4GB 内存

### 构建与 CI

- GitHub Actions 升级到最新稳定版：`actions/checkout@v7`、`dtolnay/rust-toolchain@stable`、
  `actions/setup-node@v7`、`actions/upload-artifact@v7`、`softprops/action-gh-release@v3`
- CI Node 由 22 升级到最新 LTS 26（`desktop/package.json` 最低要求 Node ≥ 24）

### 测试与文档

- 新增 7 项回归测试（共 24 项）：云端切换回收自有后端/不碰外部后端、窗口外不杀未托管
  端口监听、pid 非模型进程拒绝停止、服务退出仅回收自有后端、`llm.log` 文件级实际轮转
- README / deployment / training-plan 同步最新构建标签与安全重启方式
- **隐私复扫清除 0.0.17 历史残留**：联系人人名、方言示例中的真实转写、本机用户名路径与
  文档/注释中的内部 App 包名等全部替换为脱敏占位/配置读取（`tools/diagnose_speaker.py` 改用
  `DH_SELF_ALIASES`）；公开仓库重建为仅含 v0.0.18 的单一干净提交，旧提交对象、
  `desktop-v0.0.17` 标签与 Release 一并删除

## [0.0.17] — 2026-12-16

安全加固 + 跨平台构建 + 文档与仓库合规收尾。

### 安全

- **移除公开默认配对口令 `digital-human`**：服务端首次启动生成随机 Token
  （`dhm_` + 随机串）并写入 `env.local`，历史 `digital-human` 自动轮换；
  Mac 菜单栏壳首次模板直接生成随机 Token；Android 不再内置默认 Token，首次配对从 Mac 端复制
- `env_file_path()` 显式 `DH_ENV_FILE` 优先级修正：不再误写入代码目录或只读 bundle
- 备份恢复改为**流式落盘到临时文件**并限制 2GiB，不再整包读入内存

### 修复

- **llm.log 无上限刷屏**：改为 `RotatingFileHandler`（20MB × 5），子进程 stdout/stderr 走 PIPE
  守护线程泵入，折叠 socketserver 断连（BrokenPipe/InterruptedError）traceback
- **音频回收被饿死**：`sweep_async` 把每日 `reclaim.maybe_sweep` 移到聚合窗口 / 管线忙碌
  提前 return 之前，窗口外也能按时回收 wav
- **llama-server 跨平台**：不再硬编码 `/opt/homebrew/bin/llama-server`，按
  `DH_LLAMA_SERVER` → PATH → 常见路径查找；支持 Windows `taskkill` 与 POSIX PID 停止，
  不再全局 `pkill -f` 误杀其它端口的 llama-server；后端探测改走禁代理 opener
- **私有语料排除**：训练数据目录已加入 `.gitignore` 并取消 Git 跟踪，
  私有语料与标注产物不进入公开仓库
- 修复 `pipeline._pending` 三元素元组类型注解、修正 SQLite journal 模式文档注释

### 文档

- README 重写：目录结构单一准确、模型清单更新为当前生产组合（Mac `Qwen3.5-4B-4bit` MLX /
  手机端侧 GGUF 清洗模型）、技术栈表格归位、Windows/Linux 本地 GGUF 说明、
  日志轮转与随机配对 Token 说明
- 脱敏部署 / 验证文档中的真实对话样例与测试设备标识；训练/工具链文档不再随公开仓库分发
- 补齐 `[0.0.15]`、`[0.0.16]` 变更记录

### 测试

- 新增 4 条单测：旧默认 Token 自动轮换、显式空 Token 保留、窗口外 + 管线忙仍执行回收、
  llm 日志断连 traceback 折叠；合计 17 条全部通过

## [0.0.16] — 2026-12-16

### 修复

- `BootReceiver` 开机 / 升级时补调 `GuardService.requestRestore(context)`，复用 `restoreNow()`
- 放开 `cryptography` 版本上界到 `<52`
- 记录 Android 12+ 后台启动 FGS 无麦克风访问权限的系统限制（需用户点亮 App 后恢复采集）

## [0.0.15] — 2026-12-16

### 修复

- **本机清洗队列卡死**：`Daos.pendingCleanAll` 去掉 `status='PENDING'` 条件，改为只看
  `text != '' AND cleaned = ''`；已上传（SYNCED）的段不再被排除在清洗队列之外
- **声纹混合大簇**：`voiceprint.py` 冻结簇不再留在匹配池继续吸附，修复簇计数被钉住导致
  本人被误聚成他人标签的问题

## [0.0.14] — 2026-12-16

三路审查（ponytail-audit / 日志 / 内存 / 磁盘）+ 新基座调研后的补丁版。

### 修复

- **CHANGELOG 断更 5 个版本**：0.0.8 之后 0.0.9～0.0.13 的变更全部补回本条下方
  （这是本次审计发现的「完整性」缺口——版本在跑、日志没记）
- **版本号错位**：`196cacc` 的提交标题写 v0.0.14，但 `VERSION` 实际只升到 `0.0.13`；
  本版把 `VERSION`/Android `versionName`/`versionCode` 统一到 `0.0.14`（`versionCode 130`）
- **README 模型段过时**：模型清单已按当前部署方式分别说明（手机端 GGUF / Mac 本地模型）。

### 审查记录（2026-12-16）

| 项 | 结果 |
| --- | --- |
| 单测 `pytest server/tests/` | **13 passed** |
| Mac 运行日志（12-15/16） | 53 行全 INFO，无 ERROR/WARNING |
| 手机 App 日志（近 2000 行） | 无本 App 的 E/W |
| 内存 | Mac：DigitalHumanApp 43MB + server 46MB；手机：App 69MB，可用 6.2GB |
| 快照保留 | `_AUTO_BACKUP_KEEP=7` 滚动清理，`backups/` 495MB 稳定 |
| Agent 接入 | Hermes `available()` 10 秒缓存（按 base_url 分键），调用点 `talk.py` / `workbench_push.py` |
| 历史错误日志 | 433 条（11-28 ~ 12-14，早已停止增长）——其中 `llm probe failed` 53 条、
  `clean chunk 丢失时间戳` 19 条、`hermes timed out` 13 条，均为历史事件，非持续刷屏 |

### 模型调研（不改生产）

同日调研 2026-12 最新可替代基座：当前生产基座 Qwen3.5-4B 继续保留。

## [0.0.13] — 2026-12-12

修「手机与 Mac 不同步」——配置错误 + 端点缓存 + 诊断接口。

### 修复

- **同步配置三处错**：`macIp` 配成了手机自己的 WiFi IP、端口 8088 而非 8766；
  修后 `Endpoints.invalidate()` 让设置变更立即生效（原缓存 60 秒）
- 新增 `POST /api/v1/settings`（Agent/ADB 改配置）、`GET /api/v1/sync/status`（一次看清链路）、
  自动识别「macIp 填成手机 IP」并警告

## [0.0.12] — 2026-12-09

- 修**声纹删除后列表不刷新**（`deleteSpeaker` 只刷 speakers 没刷 roles，
  用户以为删不掉）；新增「并入本人」合并入口
- `note`/`samplePath` 补列前先查 `PRAGMA table_info`，启动不再刷
  `duplicate column name` 错误日志

## [0.0.11] — 2026-12-09

声纹角色管理：注册录音保存到 `filesDir/voiceprints/`、试听样本、
改名（全部锚点同步改）、备注、删除、备份（zip 导出到 Download）。

## [0.0.10] — 2026-12-09

- 修**工作台停在 12-04**：`report` 有行但 `uploaded_segment` 缺段 → `speech_segments=0`
- `/api/v1/report/import` 允许更好的 `summary` 覆盖本机（raw/clean 仍本机优先）
- 日报拼接层 `dedupeAdjacent()`：VAD 抖动造成的相邻重复段去重（源数据不删）

## [0.0.9] — 2026-12-09

修**语料劣化**：清洗回退到 4B 模型 + 补术语词表，实测原话恢复。

## [0.0.8] — 2026-12-07

把 0.0.7 审查里明确遗留的项全部做掉。

### 修复

- **控制台对比度**：暗色 `--faint` `#6b7484` → `#8791a2`（最差 3.38 → 5.01，
  它是 23 张卡标题/表头/空态文案共用色）；浅色强调色 teal/amber/red/blue 加深，
  Pill 底从 3.83–4.25 提到 4.69–5.15。三种用法全部 ≥4.5
- **控制台缺 `--green`**：原先拿 teal 顶替「成功/就绪」，与 Android/macOS 同语义两个色相
- **Android 触控目标**：`CollapsibleHint` 24dp → 48dp（设置页 9 处共用，全项目最差可点区域）；
  声纹弹窗 7 个按钮 44→48dp；停止回放 36→48dp；播放 32→48dp
- **三个「失败被吞」**：立即处理、日报自动生成失败、手动开始被采集时段拦截 ——
  原来都只进 logcat，用户点了按钮得不到任何反馈
- **控制台无障碍**（改前全站 0 个 aria/role）：错误条 `role=status`+`aria-live`、
  页签 `role=tablist`/`tab`/`aria-selected`、5 个输入框补 `aria-label`、
  可点 div 补 `role=button`+`tabindex` **并补 Enter/空格键盘事件**
- **还原脚本兼容两种分片格式**：当前仓库存的是原始二进制分块，旧链是 base64 文本，
  早先只写了 base64 分支 → 对当前仓库直接失败

### 移除

- 24 个零引用死符号（Kotlin 16 / Python 5 / Swift 4），逐个 `git grep` 实证后删

## [0.0.7] — 2026-12-06

三路审查（ponytail 死代码 / UI-UX 三端 / 文档合规）+ 修复。

### 修复（4 个真 bug）

- **`config.py` LLM 裸默认是 1234** —— 而该文件自己的 docstring 写着
  「从 1235 掉回 1234 → 管线照常跑完，只有干净稿与总结是空的，日志里连一条 warning 都没有」。
  默认值触发的正是它自己警告的静默丢数据。改 1235
- **`jsonString` 手写转义产出非法 JSON** —— 只处理 `\\ " \n \t` 并把 `\r` 直接删掉，
  `\b`/`\f` 等 <0x20 控制字符原样留在字符串里。改用 `kotlinx.serialization`
- **`has_alias` 漏传** —— 两份 docstring 都写明它是唤醒词线索、设计意图是
  「两边只要有一边认为在叫它就算在叫它」，但调用处没传 → Hermes 永远收到 False
- **Mac 概览页数据说反话** —— 「今日人声段」日终处理前恒为 0 且文案显示
  「今天还没有采集」。根因是 `report_dates()` 只返回已有 report 行的日期。
  新增不依赖 report 的实时口径

### 安全

- 撤掉 Tauri 的 `shell:allow-execute` 权限（capabilities 描述写着「不开 shell」
  却又授了它，自相矛盾；前端零引用）+ 删 `tauri-plugin-shell` 依赖与注册

### 移除

- 2 个「用户能调但代码不读」的死配置滑块：`DH_TTS_MING_IDLE_UNLOAD`、
  `DH_TIMESTAMP_GAP_MIN`（连同 README 两处说明）
- `tray-32.png`（与 `32x32.png` 逐字节相同）

### 文档

- 8 项失实：`_version.py`「4 个组件」实为 7 处、工具链文档版本写死、
  AGP 9.4.1→9.5.3、README 说桌面壳用 Vue 而实际无该依赖、
  `deployment.md` 声称「仓库内」的文件不存在、`server/README` 指向不存在的 docs、
  两处 mlx 端口与同文件 1235 矛盾
- NOTICE：删掉 `soundfile`（不是依赖）、补上 `mlx-audio`（直接依赖却漏列）
- README 许可证节补一条边界：**AGPL 拦不住 fork 后改名卖**（只要保持 AGPL + 开源），
  它保证的是「改了就必须开源」，不是「别人不能拿它做生意」
- 还原脚本补 SHA256 校验（README 一直承诺会校验，实际没有）
- `routes.py` 的 `force=1` 注释承诺「即使全部段都已转写过也继续重建」，
  实际 `run_for_date` 收了 `force` 从不读它 —— **未实现**，本版只把注释改如实

## [0.0.6] — 2026-12-05

设置页说明折叠 + 去重 + 留白统一；修 DSH 包可见性误判未安装。

## [0.0.5] — 2026-12-05

LLM 后端可配置（mlx / llama 双支持）+ 已验证机型说明。

## [0.0.4] — 2026-12-05

唤醒词可配置（内置词不可删 + 自定义词双模式生效）。

## [0.0.3] — 2026-12-05

- 手机端日报导入 API + versionCode 对齐已装版本
- 禁用降级静默清库 + 修复版本工具 cargo 替换
- 回归标准 AGPL 口径，移除额外商用限制条款
- 清理代码注释历史版本号 + 统一版本线

## [0.0.2] — 2026-12-05

三路审查修复 + 依赖升级 + 死代码清理。

## [0.0.1] — 2026-12-05

隐私重发后的新主线起点：版本重置、全量文档对齐、模型分片入库。
