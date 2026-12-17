# digital-human-corpus

**数字人语音语料采集与整理系统**——Android 全天录音，Mac 本地转写、分离说话人、去口气、出日报，并支持实时语音对话。

全部在本机完成，不上传云端。适合门店或办公空间做**长期对话语料沉淀**：谁在什么时候说了什么，一天结束得到一份可读的书面稿。

---

## 许可证

**AGPL-3.0**（GNU Affero General Public License v3.0）

- 可以自由使用、修改、分发，**允许商用**
- **修改后的代码必须同样以 AGPL-3.0 开源**；通过网络提供服务（SaaS）也属于分发
- 商业使用可以，但**不能闭源**
- 第三方组件与模型权重的许可见 [`NOTICE.md`](NOTICE.md)

---

## 一、它解决什么问题

传统做法是录音 → 攒一堆音频 → 事后人工听写。问题是没人愿意听写，音频躺在那儿吃灰。

| 环节 | 做什么 |
| --- | --- |
| 采集 | 手机按「说话就录」策略全天分段录音，静音不占空间 |
| 转写 | 离线 ASR（SenseVoice-Small 增量 + FunASR-Nano 终稿 / 手机端 SenseVoice） |
| 分离 | 声纹聚类，区分「谁在说话」并给出角色名 |
| 清洗 | 本地 LLM 把「嗯、那个、就是说」转成书面语，纠正行业术语，保留原意 |
| 汇总 | 按天生成日报，可直接复制给同事或存档 |
| 对话 | 唤醒词触发（默认「大锅」，可在设置页追加；应答可选 Mac 管家 / 本机模型 / 工作台） |
| 同步 | 手机离线采集，回到网络自动补传；Mac 统一汇总与导入 |

---

## 二、目录结构

```
digital-human-corpus/
├── app/                    Android 客户端（Kotlin + Compose + Room + WorkManager）
│   ├── app/src/main/assets/    kws/ 唤醒词、silero_vad.onnx、speaker/ 声纹分片
│   └── runtime/            proot 运行环境安装模块（可选扩展）
├── server/                 FastAPI 服务（ASR / 聚类 / LLM 清洗 / 日报 / TTS / 对话）
│   ├── app/                服务端核心模块
│   ├── industries/         行业词表与方言纠错表
│   ├── tests/              单元测试（stdlib unittest）
│   ├── tools/              服务端自检 / 联调脚本
│   └── run.py / *.sh       启动与 keepalive 脚本
├── macapp/                 macOS 菜单栏应用（SwiftUI，生产形态）
│   ├── Sources/            外壳源码
│   └── Scripts/            构建、签名、公证、打 dmg
├── desktop/                Tauri 2 桌面壳（Windows / Linux）
│   ├── src-tauri/          Rust 壳与打包配置
│   └── Scripts/            内嵌 Python 运行时准备脚本
├── lora/                   清洗模型模板与评测工具链（语料与权重不入库）
│   ├── prompts/            清洗 / 教师标注 prompt 模板
│   ├── terms/              行业术语表 smarthome_terms.json
│   └── scripts/            模型启动、评测、训练辅助脚本
├── training-windows/       Windows 显卡训练包（只含脚本与配置；data/ 不入库）
├── dsh-plugin/             DeepSeek Harness 插件（读语料）
├── skills/digital-human/   助手技能说明（SKILL.md）
├── tools/                  构建、装机、巡检、版本号与训练辅助脚本
├── docs/                   架构、部署、验证、评测与对接文档
├── .github/workflows/      CI（Windows / Linux 桌面壳构建）
├── VERSION                 当前版本号（唯一来源，由 tools/check-version.sh 校验）
├── CHANGELOG.md            变更日志
├── CONTRIBUTING.md         贡献指南
├── SECURITY.md             安全披露说明
└── NOTICE.md               第三方组件与模型许可
```

> **隐私边界**：`training-windows/data/`、`lora/data/`、`lora/models/`、`lora/releases/`、
> `models/`、`server/data/`、`server/env.local` 均已在 `.gitignore` 中排除。
> 仓库只保留代码、模板、脚本与文档；真实语料、模型权重、密钥与运行数据不入库。

### 模型清单

体积大的权重一律不入库；已入库的小模型见「是否入库」列。

| 模型 | 体积 | 用途 | 是否入库 |
| --- | --- | --- | --- |
| `sensevoice/model.int8.onnx` | 228 MB | ASR（增量，手机与 Mac 共用） | ❌ 需自行下载，放 `app/app/src/main/assets/sensevoice/` |
| `speaker/speaker_ecapa.onnx` | 37.8 MB | 声纹（ERes2Net base 200k，512 维） | ✅ 以 11 个 `.b64part` 分片入库，构建前用脚本还原 |
| `kws/*.onnx` | 4.5 MB | 唤醒词 | ✅ 已入库 |
| `silero_vad.onnx` | 2.2 MB | VAD | ✅ 已入库 |
| `Qwen3.5-4B-4bit`（MLX） | 2.9 GB | **Mac 主清洗 / 总结模型**（mlx-lm，端口 1235） | ❌ 不入库 |
| `smarthome-granite-v5-Q4_0.gguf` | 2.1 GB | **手机 / 端侧推荐 GGUF 模型**（llama.cpp，端口 1239） | ❌ 不入库 |
| `smarthome-4b-v10-IQ3_XXS.gguf` | 1.8 GB | 旧版手机 GGUF 清洗模型（仍兼容） | ❌ 不入库 |
| `Ming-3.0-tts-0.5B`（MLX 8bit） | — | 日报语音播报（可选，不装则退回系统 `say`） | ❌ 不入库 |
| `Fun-ASR-Nano-2512` | 2.1 GB | Mac 端日终轮 ASR（可选，热词 / 更准） | ❌ 不入库 |

> 声纹模型因单文件 37.8 MB 过大，仓库以 11 个分片保存（`speaker_ecapa.onnx.b64part0` … `b64part10`）。
> 克隆后先执行 `bash tools/restore-speaker-model.sh` 还原完整文件，**脚本会校验 SHA256**
> （39,593,765 字节），不匹配会删除产物并以非 0 退出。
> 各模型下载与配置步骤见 [`docs/deployment.md`](docs/deployment.md) 与 [`server/README.md`](server/README.md)。

### 本地 LLM 后端选型

| 平台 | 后端 | 说明 |
| --- | --- | --- |
| macOS（Apple Silicon） | **MLX（默认）** + `Qwen3.5-4B-4bit` | 服务端按聚合窗口托管 mlx-lm 进程，窗口外自动释放内存 |
| macOS / Linux / Windows | **llama.cpp（可选）** | `DH_LLM_BACKEND=llama` + `DH_LLM_SERVED_ID=<gguf 路径>`；程序自动查找 PATH 或 `DH_LLAMA_SERVER` 指向的 `llama-server(.exe)`，推荐 `smarthome-granite-v5-Q4_0.gguf` |
| 任意平台 | 云端 OpenAI 兼容 API | 工作台设置里切换云模型；Windows / Linux 未装 `llama-server` 时使用此方式 |

**平台限制**：MLX 依赖 Apple Silicon 的 Metal，Intel Mac 与 Windows / Linux 不可用；
Windows / Linux 想要**本地离线模型**时安装 llama.cpp 的 `llama-server` 并配置 GGUF 即可，否则请配置云端 API。
Android 端本机 LLM 由外部拉起的 `llama-server`（127.0.0.1:1239）提供，App 只做转发与健康检查；
未拉起时会自动退回规则清洗，不影响采集与文字稿生成（详见 `docs/ARCHITECTURE.md` 已知限制）。

---

## 三、构建与安装

### 已验证环境

| 端 | 已验证配置 | 验证内容 |
| --- | --- | --- |
| Mac | Apple Silicon（M1 Max 32GB）/ macOS 27 | 本机 ASR、MLX LLM 清洗、日报、TTS、服务端 API |
| Mac（GGUF 后端） | 同上 + `DH_LLM_BACKEND=llama` + llama.cpp | Granite V5 托管拉起、清洗实测 |
| 手机 | Android 手机 / Android 17（API 36）/ 12GB | 采集、本机 KWS 唤醒、本机清洗（Granite V5）、日报、adb 同步 |
| Windows | GitHub Actions `windows-latest` | NSIS 安装包构建（内嵌 Python 运行时与依赖、不含 mlx）；如未实机安装请按下方验证步骤自测 |

> 其他机型/系统未逐一验证。未列出的机型请先按 [`docs/deployment.md`](docs/deployment.md) 跑验证脚本。

### 环境要求

- **Mac**：Apple Silicon（M1 及以上）；或任意平台配合云端 API / llama.cpp GGUF
- **手机**：Android 9+（API 28），建议 4GB 以上内存（12GB 机型可流畅运行本地模型）
- **磁盘**：约 12GB（模型 9GB + 数据）

### 第一步：装 Mac 端

```bash
git clone https://github.com/symi-daguo/digital-human-corpus.git
cd digital-human-corpus

# 1) 还原已入库的声纹分片（校验 SHA256）
bash tools/restore-speaker-model.sh

# 2) 装服务端依赖
cd server && pip install -r requirements.txt

# 3) 下载模型（体积大，不入库；清单与链接见 docs/deployment.md）
#    - SenseVoice-Small int8（ASR）
#    - Qwen3.5-4B-4bit（MLX LLM，Mac 主模型）
#    - Ming-3.0-tts-0.5B（TTS，可选；不装则退回系统 say）

# 4) 构建并安装菜单栏应用（自动装到 /Applications）
cd ../macapp && ./Scripts/build.sh

# 可选：打 dmg
./Scripts/make-dmg.sh

# 可选：跑单元测试
cd .. && PYTHONPATH=server python3 -m unittest discover -s server/tests
```

首次启动会在 `~/Library/Application Support/DigitalHuman/env.local` **自动生成随机配对 Token**
（旧版公开默认口令 `digital-human` 会被自动轮换）；在菜单栏应用的「配对」界面或工作台「设置」里查看。

### 第二步：装手机端

```bash
cd app && ./gradlew :app:assembleRelease

# 走仓库自带脚本安装（会解除 stopped 态并拉起采集）
../tools/install-apk.sh app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

产物位于 `app/app/build/outputs/apk/release/`：

| 产物 | 说明 |
| --- | --- |
| `app-arm64-v8a-release.apk` | 绝大多数现代手机（推荐） |
| `app-armeabi-v7a-release.apk` / `app-x86_64-release.apk` | 按目标架构选择 |
| `app-universal-release.apk` | 全架构合集，体积较大 |

> 签名配置来自不入库的 `app/keystore.properties` 与 `app/keystore/`；公开仓库构建 release 时需要自备签名（或改 `assembleDebug`）。首次安装后在设置页填入 Mac 地址与配对 Token。

### 第三步：桌面壳（Windows / Linux）

Windows 安装包通过 GitHub Actions 构建（`.github/workflows/desktop-build.yml`）：

```bash
git tag desktop-v0.0.20
git push origin desktop-v0.0.20
```

推送 `desktop-v*` 标签后自动在 `windows-latest` / `ubuntu-22.04` 构建并上传 Release
（CI 使用最新稳定版 Actions 与 Node 26 LTS；`desktop/package.json` 要求 Node ≥ 24）：

- Windows：`DigitalHuman_<版本>_x64-setup.exe`（NSIS 安装包，内嵌 Python 运行时与服务端依赖，**客户机器无需预装 Python**）
- Linux：`.deb` / `.AppImage`

Windows 端本地 LLM 需要另行安装 llama.cpp 的 `llama-server.exe` 并下载 GGUF（如 `smarthome-granite-v5-Q4_0.gguf`），设置
`DH_LLM_BACKEND=llama`、`DH_LLM_SERVED_ID=<gguf 绝对路径>`，并把 `llama-server.exe` 加入 PATH 或设置 `DH_LLAMA_SERVER`；
不配本地模型时可在工作台设置里使用云端 OpenAI 兼容 API。

---

## 四、日常使用

**设一次就行**：

| 配置 | 位置 | 说明 |
| --- | --- | --- |
| 采集时间段 | 手机设置 | 只在营业时间录，其余自动停 |
| 上传网络 | 手机设置 | 「仅 WiFi」或「WiFi + 流量」，离线期间不丢，回到网络自动补传 |
| 处理时机 | Mac 工作台 | 定时（默认 13:00 / 17:45）或攒满 N 段，也可切成实时 |
| 播报音色 | Mac 设置 | Ming（高音质但慢）或系统 say（快） |
| 配对 Token | Mac「配对」/ 工作台设置 | 首次启动随机生成，可一键轮换；手机设置页填入相同的值 |

**每天你会得到**：

- 工作台「日报」页：当天对话的书面稿
- 数据目录：`data/tenants/<租户>/corpus/<日期>/` 导出的文本
- 原始音频：`data/tenants/<租户>/audio/<日期>/`（按回收策略自动清理，见第七节）

**数据在哪**：

```
~/Library/Application Support/DigitalHuman/         # macOS；Windows 在 %APPDATA%\DigitalHuman\
├── env.local                                       # 本机配置与随机配对 Token
├── logs/                                           # api.log / llm.log（20MB × 5 轮转）
└── data/
    ├── tenants/<租户>/digitalhuman.db              # 段、文字、说话人、日报
    ├── tenants/<租户>/audio/<日期>/                 # 原始音频
    ├── tenants/<租户>/corpus/<日期>/                # 清洗后的语料
    └── backups/                                    # 自动快照（启动时建，滚动保留最近 7 份）
```

**升级不会丢数据**：数据库在应用包外，APK 覆盖安装只换程序不碰私有数据，表结构迁移只加列不删列。详见第九节。

---

## 五、三种处理模式

| 模式 | 行为 | 适用 |
| --- | --- | --- |
| **实时** | 上传即处理，秒级出结果 | 测试语音对话、需要即时反馈 |
| **定时** | 只在指定时间跑（默认 13:00 / 17:45） | 平时用，省电省内存 |
| **攒批** | 攒满 N 段（默认 30）再跑 | 白天没人管，晚上统一处理 |

```bash
tools/agg-mode.sh status     # 看当前模式
tools/agg-mode.sh realtime   # 切实时
tools/agg-mode.sh window     # 切定时 + 攒批
```

切换是**热更新**，不重启服务、不中断采集。

---

## 六、技术栈

| 层 | 选型 |
| --- | --- |
| Android | Kotlin 2.4.21 / AGP 9.5.3 / Compose BOM 2026.09 / Room 2.8.5 / WorkManager 2.12.0 |
| 服务端 | Python 3.13 / FastAPI / SQLite（默认 rollback journal 模式） |
| ASR | sherpa-onnx + SenseVoice-Small int8（离线）；Mac 可选 FunASR-Nano / whisper.cpp 兜底 |
| VAD | Silero VAD |
| 声纹 | ERes2Net base 200k（3D-Speaker，512 维 ONNX，经 sherpa-onnx 推理） |
| LLM（Mac） | Qwen3.5-4B-4bit（mlx-lm） |
| LLM（手机 / 端侧） | Granite V5 `smarthome-granite-v5-Q4_0.gguf`（llama.cpp） |
| LLM（通用 GGUF） | llama.cpp `llama-server`（Mac / Linux / Windows 可配置） |
| TTS | Ming-3.0-tts-0.5B（MLX）/ macOS say |
| Mac 壳 | SwiftUI（菜单栏） |
| 桌面壳 | Tauri 2 + Rust（Windows / Linux，UI 由服务端 `/console` 渲染） |

### 两端的 ASR / LLM 为什么不一样（给准备部署的伙伴）

| 环节 | 手机端 | Mac 端 | 为什么分开 |
| --- | --- | --- | --- |
| ASR | SenseVoice-Small **int8 ONNX（228MB）**，sherpa-onnx 推理 | SenseVoice-Small 增量 + FunASR-Nano 终稿（可选） | 手机内存/体积受限，228MB 是端侧可行上限；Mac 有统一内存可跑更准的模型 |
| LLM 清洗 | `smarthome-granite-v5-Q4_0.gguf`（2.1GB，llama.cpp，32K 上下文） | Qwen3.5-4B-4bit（2.9GB，mlx-lm） | 手机要小、Mac 要快；两端各自最优，手机端由本机 llama-server 1239 提供 |
| TTS | 无（手机只采集） | Ming-3.0-tts-0.5B 或系统 say | 播报在 Mac 端 |

- 手机端 SenseVoice int8 是**推理模型，不能微调**；行业词的补救在文本层做
  （`lora/terms/smarthome_terms.json` 术语表 + 同音错字映射，由清洗模型纠正）
- Mac 端可选 **Fun-ASR-Nano-2512**（Apache-2.0，原生支持 hotwords 热词）；
  模型目录 `Qwen3-0.6B/` 需包含 `vocab.json` 与 `merges.txt`（缺任一文件时自动降级为保留增量转写，不会中断服务），
  2.1GB PyTorch 格式，**只能跑 Mac，进不了手机**；对比见 [`docs/asr-stack-comparison-2026-12-03.md`](docs/asr-stack-comparison-2026-12-03.md)
- 模型调研与实测记录见 [`docs/verification.md`](docs/verification.md) 与 [`docs/model-selection-2026-11.md`](docs/model-selection-2026-11.md)

---

## 七、数据保留与磁盘

| 数据 | 保留策略 | 说明 |
| --- | --- | --- |
| 原始音频 `audio/<日期>/*.wav` | 该日**日终（final）跑完后删除**；未终稿的**超 7 天自动删** | 每天独立回收一轮，不受聚合窗口 / 管线忙碌影响 |
| 语料音频副本 `corpus/<日期>/wavs/` | 同上 | 与 audio 同一套规则 |
| 低信息密度段音频 | ≥3 天即可优先删 | 无实体信号且有效字很少的「口气类」段 |
| 转写文本（数据库） | **永久** | 回收只删 wav，文本一条不动 |
| 语料 `corpus.jsonl` | **永久** | 日报与检索的数据源 |
| 日报 / 备份包 | **永久**（备份可手删） | `data/backups/` 可手动清理旧包 |
| 日志 `logs/api.log`、`logs/llm.log` | 按大小轮转：20MB × 5 份 | 超过阈值自动切分，防止无限增长 |

本地文字模型统一由服务端按处理窗口 / 数量触发启停（Mac 壳不再直接拉起 mlx-lm），
所有后端输出都写入同一套轮转日志；切云端或退出服务时会回收自己拉起的模型进程。

可调参数（`server/env.local`）：`DH_RECLAIM_AFTER_DAYS`（默认 7）、
`DH_RECLAIM_LOWVALUE_DAYS`（默认 3）、`DH_RECLAIM=0` 可整体停用。

---

## 八、数据安全

1. 数据在 `~/Library/Application Support/`（Windows `%APPDATA%\DigitalHuman\`），在安装包外——换包不碰
2. APK 用 `install -r` 覆盖，只换程序不碰私有数据；**签名一致**且 `versionCode` 递增才能覆盖
3. 建表全部 `CREATE TABLE IF NOT EXISTS`；迁移只 `ALTER TABLE ADD COLUMN`；无 `DROP TABLE`
4. 每次启动自动做数据库快照，滚动保留最近 7 份
5. 服务默认开启 Token 鉴权（恒定时间比较）；首次启动生成随机配对 Token 写入 `env.local`；
   若显式把 Token 留空，服务拒绝绑定非 loopback 地址
6. 本地 HTTP 走自签 TLS；语音对话与上传凭据不会默认识别到云端
7. **自己再做一层**：定期把 `data/tenants/<租户>/` 整个目录复制到外部硬盘

安全披露流程见 [`SECURITY.md`](SECURITY.md)。

---

## 九、文档

- [`docs/deployment.md`](docs/deployment.md)——模型下载清单、三端构建细节、Windows / Linux 注意事项、常见故障排查、macOS 签名与公证。
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)——系统架构与模块边界。
- [`docs/verification.md`](docs/verification.md)——历史验证记录与实测数据。
- [`docs/workbench-integration.md`](docs/workbench-integration.md)——工作台对接接口与配置。
- [`docs/thermal-safety.md`](docs/thermal-safety.md)——手机端温控与功耗安全设计。
- [`CHANGELOG.md`](CHANGELOG.md)——版本演进记录。
- [`CONTRIBUTING.md`](CONTRIBUTING.md)——贡献与提交规范。
- [`skills/digital-human/SKILL.md`](skills/digital-human/SKILL.md)——助手技能说明。

接口定义在 `server/app/routes.py`，数据结构在 `server/app/store.py` 的 `SCHEMA`。

---

## 十、许可

代码以 **AGPL-3.0** 发布，见 [`LICENSE`](LICENSE)。第三方组件与模型的许可、以及各自的使用限制见 [`NOTICE.md`](NOTICE.md)。

> 模型权重不入库（体积与许可原因）。商用前请自行复核各模型条款，本项目不对第三方模型的可商用性作担保。