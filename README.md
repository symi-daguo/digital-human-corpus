# digital-human-corpus

**数字人语音语料采集与整理系统**——Android 全天录音，Mac 本地转写、分离说话人、去口气、出日报，并支持实时语音对话。

全部在本机完成，不上传云端。适合门店或办公空间做**长期对话语料沉淀**：谁在什么时候说了什么，一天结束得到一份可读的书面稿。

**当前版本：0.6.1**（根目录 `VERSION` 为唯一来源，`tools/check-version.sh` 校验各端与在线展示页版本一致）。

> **在线宣传页与免费下载**：**[https://www.cnsymi.cn/digital-human-corpus/](https://www.cnsymi.cn/digital-human-corpus/)**（界面预览、Android 与 Windows/Linux 正式安装包下载、SHA256 校验值与许可说明；源文件在 `docs/showcase/`，版本随 `bump-version.sh` 同步，Release 资产上传后运行 `python3 tools/update-showcase-hashes.py` 回填官方大小与哈希，`--check` 只核对不写入）。

> **发布说明**：Android 0.6.1 安装包（arm64）在 Release **`android-v0.6.1`**，Windows / Linux 桌面壳在 **`desktop-v0.6.1`**（均与主线 `0.6.1` 同源构建；推送 `desktop-v*` 标签触发 GitHub Actions 构建桌面端）；旧版本 Release 在发布新版本后清理，避免误下载。
>
> **本仓库不提供训练脚本、训练数据或模型权重，使用者可使用自己的数据另行训练。**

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
| 转写 | 离线 ASR（手机端：轻量流式兜底，可选「语音增强包」SenseVoice + 声纹、可选「精准语音包」Qwen3-ASR-0.6B；服务端：SenseVoice 增量 + Qwen3-ASR / FunASR-Nano 终稿） |
| 分离 | 声纹聚类，区分「谁在说话」并给出角色名 |
| 清洗 | 本地 LLM 把「嗯、那个、就是说」转成书面语，纠正行业术语，保留原意 |
| 汇总 | 按天生成日报，可直接复制给同事或存档 |
| 对话 | 唤醒词触发（默认「亖米」，可在设置页改成自己的词或追加个人词（仅存本机）；应答可选 Mac 管家 / 本机模型 / 工作台） |
| 同步 | 手机离线采集，回到网络自动补传；Mac 统一汇总与导入 |

---

## 二、目录结构

```
digital-human-corpus/
├── app/                    Android 客户端（Kotlin + Compose + Room + WorkManager）
│   ├── app/src/main/assets/    asr_light/ 轻量离线 ASR、kws/ 唤醒词、silero_vad.onnx、清洗 prompt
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
├── dsh-plugin/             DeepSeek Harness 插件（读语料）
├── skills/digital-human/   助手技能说明（SKILL.md）
├── tools/                  构建、装机、巡检、版本号与诊断脚本
├── docs/                   架构、部署、对接与安全文档
├── .github/workflows/      CI（Windows / Linux 桌面壳构建）
├── VERSION                 当前版本号（唯一来源，由 tools/check-version.sh 校验）
├── CHANGELOG.md            变更日志
├── CONTRIBUTING.md         贡献指南
├── SECURITY.md             安全披露说明
└── NOTICE.md               第三方组件与模型许可
```

> **隐私边界**：`models/`、`server/data/`、`server/env.local`、`*.db`、录音与个人模型资产等均已在 `.gitignore` 中排除。
> 仓库只保留运行代码、运行时模板与公开文档；真实语料、模型权重、密钥与运行数据不入库。

### 模型清单

体积大的权重一律不入库；已入库的小模型见「是否入库」列。

| 模型 | 体积 | 用途 | 是否入库 |
| --- | --- | --- | --- |
| `asr_light/*`（流式 Zipformer 中文 14M int8 ×3 + tokens） | 约 24 MB | 手机基础离线 ASR（无服务端兜底识别） | ✅ 已入库（Apache-2.0，见 NOTICE） |
| `sensevoice/model.int8.onnx` | 228 MB | 手机可选「语音增强包」高精度 ASR；Mac 增量 ASR | ❌ 不入 APK；手机端在设置页一键下载，Mac 自行下载 |
| `speaker/speaker_ecapa.onnx` | 37.8 MB | 手机可选「语音增强包」声纹；Mac 声纹 | ❌ 基础 APK 不含；随手机语音增强包下载（约 188 MB 压缩包，解压约 266 MB） |
| `kws/*.onnx` | 4.5 MB | 唤醒词 | ✅ 已入库 |
| `silero_vad.onnx` | 2.2 MB | VAD | ✅ 已入库 |
| `Qwen3.5-4B-4bit`（MLX） | 2.9 GB | **Mac 主清洗 / 总结模型**（mlx-lm，端口 1235）；可选挂载本地 LoRA 适配器（`DH_LLM_ADAPTER_PATH`，私有目录） | ❌ 不入库 |
| 端侧 GGUF 清洗模型（2.1 GB 级） | ~2 GB | **手机 / 端侧推荐 GGUF 模型**（llama.cpp，端口 1239） | ❌ 不入库，需自行准备 |
| `Ming-3.0-tts-0.5B`（MLX 8bit） | 约 1.5 GB | 本地 TTS 主后端（常驻子进程热加载，空闲 120s 自动退出释放内存；不装则退回系统 `say`） | ❌ 不入库 |
| `Qwen3-ASR-0.6B`（int8 ONNX） | 约 0.96 GB | **Mac 日终轮首选 ASR**（Apache-2.0，`auto` 模式模型齐全时优先；长段完整、英文混说与多语种强）；手机可选「精准语音包」 | ❌ 不入库；手机端在设置页按需下载 |
| `Fun-ASR-Nano-2512` | 约 1 GB | Mac 日终轮备选 ASR（`Qwen3-ASR` 未安装时 `auto` 自动回退使用） | ❌ 不入库 |

> 0.4.0 起基础手机 APK 只带约 24 MB 轻量流式 ASR（APK 约 76 MiB，原 318 MiB）；SenseVoice 与声纹移入
> 「离线语音增强包」（`https://www.cnsymi.cn/digital-human-corpus/models/phone-voice-pack-v1.zip`，
> 约 188 MB，解压约 266 MB，SHA256 `07c1df5d9362bd2d5fbc8d91922733f0f0f85cabe6d01e2d050a13167d966c80`）。
> 0.5.0 起新增「精准语音包」（Qwen3-ASR-0.6B int8，`https://www.cnsymi.cn/digital-human-corpus/models/qwen3-asr-pack-v1.zip`，
> 约 812 MB，解压约 941 MB，SHA256 `cda9f7bc5541808c92813dbdf90c585537d8ac26b07f272cb9be437faaaeac5e`）；安装后离线转写优先走 Qwen3-ASR，
> 冷加载约 1.5 GB；连续转写 native 超 2.2 GB 或满 8 段立即重建，**空闲 60 秒自动整引擎释放**，不常驻后台。
> 两个包的下载主源均为 GitHub Release 资产（`model-packs-v1`，经 gh-proxy.com），`cnsymi.cn` 站点直链自动回退。
> 手机设置 → 语音与角色可分别下载/移除「离线语音增强包」「精准语音包」；未安装时基础轻量 ASR 仍可离线识别，但精度较低且声纹暂不可用。
> 卡片按本机总内存与可用存储给出建议：增强包 ≥6GB 推荐（<600 MB 可用存储禁止下载）；精准包 ≥8GB 推荐、需 ≥2.5 GB 可用存储。
> 各模型下载与配置步骤见 [`docs/deployment.md`](docs/deployment.md) 与 [`server/README.md`](server/README.md)。
> **可选 LoRA 适配器**：Mac 的 mlx-lm 后端支持 `DH_LLM_ADAPTER_PATH=<目录>`（含 `adapter_config.json` 与 `adapters.safetensors`）。
> 本仓库**不附带训练语料与适配器权重**；私有语料与训练产物请放在仓库外目录（已被 `.gitignore` 排除的路径也不要提交）。

### 本地 LLM 后端选型

| 平台 | 后端 | 说明 |
| --- | --- | --- |
| macOS（Apple Silicon） | **MLX（默认）** + `Qwen3.5-4B-4bit` | 服务端按聚合窗口托管 mlx-lm 进程，窗口外自动释放内存；可选 `DH_LLM_ADAPTER_PATH=<仓库外适配器目录>` 挂载 LoRA（0.6.1 起桌面安装包内置该支持） |
| macOS / Linux / Windows | **llama.cpp（可选）** | `DH_LLM_BACKEND=llama` + `DH_LLM_SERVED_ID=<gguf 路径>`；程序自动查找 PATH 或 `DH_LLAMA_SERVER` 指向的 `llama-server(.exe)` |
| 任意平台 | 云端 OpenAI 兼容 API | 工作台设置里切换云模型；Windows / Linux 未装 `llama-server` 时使用此方式 |

**Android 构建**：Kotlin + Jetpack Compose，JVM target 17 / compileSdk 37.2（v0.1.5 起不再包含 SceneView/Filament 3D 渲染依赖）。

**平台限制**：MLX 依赖 Apple Silicon 的 Metal，Intel Mac 与 Windows / Linux 不可用；
Windows / Linux 想要**本地离线模型**时安装 llama.cpp 的 `llama-server` 并配置 GGUF 即可，否则请配置云端 API。
Android 端本机 LLM 由外部拉起的 `llama-server`（127.0.0.1:1239）提供，App 只做转发与健康检查；
未拉起时会自动退回规则清洗，不影响采集与文字稿生成。

---

## 三、构建与安装

### 已验证环境

| 端 | 已验证配置 | 验证内容 |
| --- | --- | --- |
| Mac | Apple Silicon（M1 Max 32GB）/ macOS 27 | 本机 ASR、MLX LLM 清洗、日报、TTS、服务端 API |
| Mac（GGUF 后端） | 同上 + `DH_LLM_BACKEND=llama` + llama.cpp | 本地 GGUF 模型托管拉起、清洗 |
| 手机 | Android 手机 / Android 17（API 36）/ 12GB | 采集、本机 KWS 唤醒、本机清洗、日报、adb 同步 |
| Windows | GitHub Actions `windows-latest` | NSIS 安装包构建（内嵌 Python 运行时与依赖、不含 mlx）；如未实机安装请按验证步骤自测 |

> 其他机型/系统未逐一验证。未列出的机型请先按 [`docs/deployment.md`](docs/deployment.md) 执行部署与验证。

### 环境要求

- **Mac**：Apple Silicon（M1 及以上）；或任意平台配合云端 API / llama.cpp GGUF
- **手机**：Android 9+（API 28），建议 4GB 以上内存（12GB 机型可流畅运行本地模型）
- **磁盘**：约 12GB（模型约 9GB + 数据）

### 第一步：装 Mac 端

```bash
git clone https://github.com/symi-daguo/digital-human-corpus.git
cd digital-human-corpus

# 1) 装服务端依赖
cd server && pip install -r requirements.txt

# 2) 下载模型（体积大，不入库；清单与链接见 docs/deployment.md）
#    - SenseVoice-Small int8（ASR）
#    - Qwen3.5-4B-4bit（MLX LLM，Mac 主模型）
#    - Ming-3.0-tts-0.5B（TTS，可选；不装则退回系统 say）
#    - Qwen3-ASR-0.6B int8 ONNX（日终精修 ASR，可选；不装则自动用 Fun-ASR-Nano）

# 3) 构建并安装菜单栏应用（自动装到 /Applications）
cd ../macapp && ./Scripts/build.sh

# 可选：打 dmg
./Scripts/make-dmg.sh

# 可选：跑单元测试
cd .. && PYTHONPATH=server python3 -m unittest discover -s server/tests
```

首次启动会在 `~/Library/Application Support/DigitalHuman/env.local` **自动生成随机配对 Token**
（旧版公开默认口令会被自动轮换）；在菜单栏应用的「配对」界面或工作台「设置」里查看。

### 第二步：装手机端

```bash
cd app && ./gradlew :app:assembleRelease

# 走仓库自带脚本安装（会解除 stopped 态并拉起采集）
../tools/install-apk.sh app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

产物位于 `app/app/build/outputs/apk/release/`：

默认只产出 **`app-arm64-v8a-release.apk`**（适配现代主流手机与 arm64 模拟器），避免每次构建多出三个包占约 1GB 磁盘。
需要多架构或 x86_64 模拟器时显式传参：`./gradlew :app:assembleRelease -PabiFilters=arm64-v8a,armeabi-v7a,x86_64 -PuniversalApk=true`。

| 产物 | 说明 |
| --- | --- |
| `app-arm64-v8a-release.apk` | **默认产物**：arm64-v8a 主流真机（推荐，`install-apk.sh` 默认查找此文件） |
| `app-armeabi-v7a-release.apk` / `app-x86_64-release.apk` | 需用 `-PabiFilters=...` 显式指定架构时才生成 |
| `app-universal-release.apk` | 全架构合集（约 424MB），需加 `-PuniversalApk=true` 才生成 |

> 签名配置来自不入库的 `app/keystore.properties` 与 `app/keystore/`；公开仓库构建 release 时需要自备签名（或改 `assembleDebug`）。首次安装后在设置页填入 Mac 地址与配对 Token。

### 第三步：桌面壳（Windows / Linux）

```bash
cd desktop
npm install
npm run tauri build
```

Windows 安装包也可通过 GitHub Actions 构建（`.github/workflows/desktop-build.yml`，推送 `desktop-v*` 标签触发）：

- Windows：`DigitalHuman_<版本>_x64-setup.exe`（NSIS 安装包，内嵌 Python 运行时与服务端依赖，**客户机器无需预装 Python**）
- Linux：`.deb` / `.AppImage`

Windows 端本地 LLM 需要另行安装 llama.cpp 的 `llama-server.exe` 并下载 GGUF，设置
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
| 播报音色 | Mac 设置 | Ming 常驻子进程（自然女声，热态每句约 1.5～2.5s，空闲自动释放内存）或系统 say（秒出声） |
| 配对 Token | Mac「配对」/ 工作台设置 | 首次启动随机生成，可一键轮换；手机设置页填入相同的值 |

> 手机设置页按「服务与连接 / 采集与触发 / 语音与角色 / 后台与存储 / 数据与洞察」分组，默认全部折叠为一行摘要，点开对应组才显示卡片（0.3.0 起）；「保存设置 / 还原」始终固定在分组下方，不必翻完整页。

**每天你会得到**：

- 工作台「日报」页：当天对话的书面稿
- 工作台「手机诊断」页：不连 ADB 查看手机采集心跳、麦克风静音/卡死告警、近 24 小时时间轴空窗与手机端运行日志（手机端联网即每 30 秒上报，外网经中转也可达）
- 团队 OTA 推送升级（0.1.10+）：在「手机诊断 → 团队版本推送升级」上传正式签名 APK 并开启推送，团队手机自动在后台下载、校验 SHA256 与签名并提示安装（最后一步系统安装确认由成员在手机上点一次）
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
| Android | Kotlin 2.5.0 / AGP 9.5.3 / compileSdk 37.2 / Compose BOM 2026.12.00 / Ktor 3.6.3 / Room 2.8.5 / WorkManager 2.12.0 / sherpa-onnx AAR 2.0.4 |
| 服务端 | Python 3.13 / FastAPI 0.168.3 / Uvicorn 0.58.0 / SQLite（默认 rollback journal 模式） |
| ASR | 手机：sherpa-onnx 2.0.4 + 轻量流式 Zipformer 基础包，可选 SenseVoice 增强包、可选 Qwen3-ASR-0.6B 精准包（优先）；服务端：SenseVoice-Small int8（增量）+ Mac 日终 `auto` 优先 Qwen3-ASR-0.6B（未装回退 Fun-ASR-Nano），可选 whisper.cpp 兜底 |
| VAD | Silero VAD |
| 声纹 | ERes2Net base 200k（3D-Speaker，512 维 ONNX，经 sherpa-onnx 推理） |
| LLM（Mac） | Qwen3.5-4B-4bit（mlx-lm 0.32.2） |
| LLM（手机 / 端侧） | llama.cpp + GGUF（由外部拉起，自备模型） |
| LLM（通用 GGUF） | llama.cpp `llama-server`（Mac / Linux / Windows 可配置） |
| TTS | Ming-3.0-tts-0.5B（MLX 常驻子进程，空闲自动回收）/ macOS say（回退） |
| Mac 壳 | SwiftUI（菜单栏） |
| 桌面壳 | Tauri 2 + Rust（Windows / Linux，UI 由服务端 `/console` 渲染） |

### 两端的 ASR / LLM 为什么不一样

| 环节 | 手机端 | Mac 端 | 为什么分开 |
| --- | --- | --- | --- |
| ASR | 基础包内置轻量流式 ASR（约 24MB）；可选 SenseVoice 增强包（约 266MB）与 Qwen3-ASR 精准包（约 941MB，优先级最高，冷加载约 1.5GB、超阈值重建、空闲 60 秒释放） | SenseVoice-Small 增量 + Qwen3-ASR 日终（auto，未装回退 Fun-ASR-Nano） | 手机默认轻量、按需下载；精准包精度最高但占约 1.5GB，仅高内存机型推荐且不常驻；Mac 端模型放独立子进程运行、空闲整进程退出 |
| LLM 清洗 | 可选端侧 GGUF 模型（llama.cpp，32K 上下文；未装/未启动时规则清洗） | Qwen3.5-4B-4bit（2.9GB，mlx-lm） | 按端侧资源分别选型：手机侧重体积与内存，Mac 侧重速度与效果；手机端由本机 llama-server 1239 提供 |
| TTS | 无（手机只采集） | Ming-3.0-tts-0.5B 常驻子进程或系统 say | 播报在 Mac 端，模型不占主服务进程内存 |

- 手机端 SenseVoice int8 是**推理模型，不能微调**；行业词的补救在文本层做（行业术语表与同音错字映射，由清洗模型纠正）。
- Mac 日终后端默认 `DH_ASR_BACKEND_FINAL=auto`：优先使用 **Qwen3-ASR-0.6B int8**（Apache-2.0，经 `sherpa-onnx` 原生推理，不依赖 PyTorch；需目录含 `conv_frontend.onnx`、`encoder.int8.onnx`、`decoder.int8.onnx` 与 `tokenizer/`），模型缺失时自动回退 **Fun-ASR-Nano-2512**。热词在配置层以空格分隔填写，服务端统一转成模型要求的逗号分隔传入；建议写 5～10 个真专名（英文专名用标准大小写如 `KNX`、`Matter`），不要塞行业通用词。模型只在 `model_worker` 子进程内运行，空闲自动退出，主服务进程不加载模型。
- **算力选档**：`/api/capability` 以「配置了可用模型」判 `compute`，窗口外 LLM 进程退出也不会让手机误判 `storage`；手机本机 llama-server 未启动时跳过本地清洗且不消耗重试次数。手机设置页可填任意 Mac / Windows / Linux 服务端地址、端口与 Token，局域网不通时可自动走可选外网中转；算力模式在设置页可选（自动 / 仅本机 / 优先 Mac），保存即生效。
- **长音频引擎回收**：>12s 音频转写后标记重建，在长音频 / 满 100 次 / Native 内存高水位时重建 ASR 与声纹引擎，控制内存峰值。
- **OpenAI 兼容 ASR 端点**：`POST /v1/audio/transcriptions`（兼容 `/audio/transcriptions`，Bearer DH Token，30MB 上限，非 16k 单声道 WAV 自动转码），免鉴权探活 `GET /v1/health`、`GET /health`；详见 `server/README.md`。
- **Mac 端流水线模型不常驻父进程**：音频分类、ASR、声纹提取跑在按需子进程 `model_worker` 里，空闲 `DH_MODEL_IDLE_SEC`（默认 180 秒）后由 `model_rpc` 整进程退出、系统整块回收内存；`run.py` 空闲约 40–100MB。

---

## 七、数据保留与磁盘

| 数据 | 保留策略 | 说明 |
| --- | --- | --- |
| 原始音频 `audio/<日期>/*.wav` | 该日**日终（final）跑完后删除**；未终稿的**超 7 天自动删** | 每天独立回收一轮，不受聚合窗口 / 管线忙碌影响 |
| 语料音频副本 `corpus/<日期>/wavs/` | 同上 | 与 audio 同一套规则 |
| 低信息密度段音频 | ≥3 天即可优先删 | 无实体信号且有效字很少的「口气类」段 |
| 转写文本（数据库） | **长期保留**（不随音频回收删除） | 回收只删 wav，文本保留在数据库中，除非手动清理 |
| 语料 `corpus.jsonl` | **长期保留** | 日报与检索的数据源 |
| 日报 / 备份包 | **长期保留**（备份可手动清理） | `data/backups/` 可手动清理旧包 |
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
6. 本地服务走自签 HTTPS（TLS）；语音对话与上传凭据不会默认识别到云端
7. **自己再做一层**：定期把 `data/tenants/<租户>/` 整个目录复制到外部硬盘

安全披露流程见 [`SECURITY.md`](SECURITY.md)。

---

## 九、文档

- [`docs/deployment.md`](docs/deployment.md)——模型清单、Mac / Android / 桌面端构建与安装、常见故障排查、macOS 签名与公证。
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)——系统架构与部署形态说明。
- [`docs/workbench-integration.md`](docs/workbench-integration.md)——工作台对接接口与配置。
- [`docs/thermal-safety.md`](docs/thermal-safety.md)——手机端温控与内存安全设计。
- [`CHANGELOG.md`](CHANGELOG.md)——版本演进记录。
- [`CONTRIBUTING.md`](CONTRIBUTING.md)——贡献与提交规范。
- [`skills/digital-human/SKILL.md`](skills/digital-human/SKILL.md)——助手技能说明。

接口定义在 `server/app/routes.py`，数据结构在 `server/app/store.py` 的 `SCHEMA`。

### 部署后自检（验证方式）

```bash
# 1) 版本一致
bash tools/check-version.sh

# 2) 服务存活（本地自签证书加 -k）
curl -sk https://127.0.0.1:8766/v1/health
# 期望：{"ok":true,"status":"ok","version":"0.6.1"}

# 3) 单元测试
PYTHONPATH=server python3 -m unittest discover -s server/tests
```

---

## 十、常见问题（FAQ）

**Q：仓库里为什么没有模型权重？**
A：大模型权重不入库，按 [`docs/deployment.md`](docs/deployment.md) 与 [`server/README.md`](server/README.md) 自行下载或准备；已入库的小模型（轻量 ASR、唤醒词、Silero VAD，合计约 30 MB）与可选语音包清单见上表与 [`NOTICE.md`](NOTICE.md)。

**Q：可以拿你们的训练脚本、训练数据或模型自己训练吗？**
A：本仓库不提供训练脚本、训练数据或模型权重，使用者可使用自己的数据另行训练。

**Q：需要联网或注册账号吗？**
A：默认全部本机离线运行（ASR、LLM 清洗、TTS、存储均在本机）；只有你主动配置云端 OpenAI 兼容 API 时才会出网。

**Q：手机端必须装模型吗？**
A：不一定。手机端可直接采集并把音频交给 Mac 服务端处理；只有希望手机本机清洗时才需要自行准备并拉起端侧 GGUF 模型。

**Q：数据会不会上传到你们的服务器？**
A：不会。项目没有遥测、没有云同步；数据都在你本机 `~/Library/Application Support/DigitalHuman/`（或 `%APPDATA%\DigitalHuman\`）。

**Q：如何确认部署成功？**
A：按第九节「部署后自检」跑版本校验、健康检查与单元测试；手机侧安装后在设置页连接 Mac，状态页显示已连接且开始采集即可。

**Q：如何获取 Windows / Linux 桌面安装包？**
A：推送 `desktop-vX.Y.Z` 标签后由 GitHub Actions 构建并上传到 Releases；macOS 安装包由 `macapp/Scripts/build.sh` 本地构建并签名。

---

## 十一、许可

代码以 **AGPL-3.0** 发布，见 [`LICENSE`](LICENSE)。第三方组件与模型的许可、以及各自的使用限制见 [`NOTICE.md`](NOTICE.md)。

> 模型权重不入库（体积与许可原因）。商用前请自行复核各模型条款，本项目不对第三方模型的可商用性作担保。
