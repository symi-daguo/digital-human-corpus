# 部署文档

面向自己部署的人或替他执行的智能体。**从上往下做，每步给了判据；判据不过就别往下走。**

---

## 零、这套东西有哪些件

| 件 | 是什么 | 关键事实 |
| --- | --- | --- |
| 服务端 | Python（FastAPI），监听 `0.0.0.0:8766`（TLS）+ `127.0.0.1:8767`（明文，仅本机） | 对外只走 HTTPS，证书首次启动自动生成 |
| 工作台 | 服务端渲染的网页 | 壳内是 `http://127.0.0.1:8767/console`；局域网是 `https://<IP>:8766/console` |
| Mac 壳 | SwiftUI 菜单栏应用「数字人服务」 | 拉起服务、探活、托盘常驻、开机自启。**关窗口不退服务** |
| 桌面壳 | Tauri 应用（Windows / Linux） | 同上，复用工作台 |
| 数据 | `~/Library/Application Support/DigitalHuman`（Mac）<br>`%APPDATA%\DigitalHuman`（Win） | 在应用包外，升级不会带走 |
| 手机端 | Android App | 局域网连 8766 上传语料 |

---

## 一、模型下载（必做）

模型体积大、许可各异，**不入库**。放到 `~/Library/Application Support/DigitalHuman/models/` 与 `llm-models/` 下。

| 模型 | 用途 | 大小 | 来源 |
| --- | --- | --- | --- |
| `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` | 离线 ASR | 229M | [sherpa-onnx 模型库](https://github.com/k2-fsa/sherpa-onnx/releases) |
| `FunASR-nano-onnx` | 二级 ASR（可选，提升准确率）；`Qwen3-0.6B/` 下必须含 `vocab.json` 与 `merges.txt`，缺失任一文件时服务端自动降级保留增量转写（不会崩溃） | 1.5G | ModelScope / HuggingFace |
| `speaker_ecapa.onnx` | 声纹（说话人分离） | 37.8 MB | speechbrain / 手机端随「语音增强包」下载，不入 APK |
| `silero_vad.onnx` | 语音活动检测 | 2.2M | 仓库已含（`app/app/src/main/assets/`） |
| `audio_tagging` | 非人声过滤 | 247M | YAMNet / AST |
| `Qwen3.5-4B-4bit` | 文本清洗 / 日报 / 对话 | 2.9G | HuggingFace（mlx-community） |
| `ming-3.0-tts-0.5b-mlx` | 语音播报（可选，常驻子进程空闲自动释放内存） | 1.5G | HuggingFace（inclusionAI） |
| `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25` | 日终精修 ASR（可选，日终 `auto` 优先；未装自动用 Fun-ASR-Nano） | 约 0.96G（解压后） | `k2-fsa/sherpa-onnx` Release（命令见 `server/README.md` 模型下载节） |

**判据**：`ls ~/Library/Application\ Support/DigitalHuman/models/` 能看到上表目录。

> **手机基础包模型（0.4.0 起）**：APK 只内置 `app/app/src/main/assets/asr_light/` 的轻量流式 ASR（约 24 MB，已入库，Gradle `preBuild` 会检查 4 个文件存在）；SenseVoice、声纹与 Qwen3-ASR 不在 APK 内，手机设置 → 语音与角色 → 「离线语音增强包」（约 188 MB）与「精准语音包」（约 812 MB）按需下载（见 README 模型清单）。无需再为构建而执行 `tools/restore-speaker-model.sh`。
> 此外，release 构建的 `BuildConfig.DEFAULT_MAC_HOST` 固定为空串（不会把构建机 `dh.properties` 里的局域网地址编译进发布包）；
> 手机首次安装后在「设置 → Mac 服务连接」里填 Mac 地址即可。
> 个人昵称唤醒词默认不入代码：Mac 侧在本地 `env.local` 配 `DH_TALK_ALIAS_GROUPS_JSON='{"你的昵称":["你的昵称","同音字"]}'` 与
> `DH_SELF_ALIASES=你的昵称`（本文件不入库）；手机侧在「设置 → 实时对话 → 唤醒词」里追加个人词（存手机本地 DataStore）。

> Ming 不装也能跑——播报会退回 macOS `say`，只是音质差一些。
> 手机端本地清洗所需的 GGUF 模型与 Mac 端清洗模型均由使用者按自身环境自行准备；本仓库不提供模型权重。

---

## 二、Mac 端（生产形态）

### 2.1 服务端依赖

```bash
cd server
pip install -r requirements.txt
```

**判据**：`python -c "import fastapi, sherpa_onnx, numpy"` 无报错。

### 2.2 构建菜单栏应用

```bash
cd macapp
./Scripts/build.sh
```

脚本会：编译 Swift → 打包内嵌 Python 运行时 → 装到 `/Applications`。

**判据**：
```bash
ls /Applications/数字人服务.app          # 存在
cat /Applications/数字人服务.app/Contents/Resources/VERSION   # 与仓库根 VERSION 一致
```

### 2.3 启动

```bash
open -a "数字人服务"
sleep 15
curl -sk --noproxy '*' https://127.0.0.1:8766/v1/health
```

**判据**：返回 `{"ok": true, "status": "ok", "version": "..."}`。菜单栏出现图标。

> 首次启动会生成自签证书，`curl` 需要 `-k`。

### 2.4 可选：Mac 本地 LoRA 清洗适配器

Mac 的 mlx-lm 后端支持挂载本地训练的 LoRA 适配器（`DH_LLM_ADAPTER_PATH=<适配器目录>`，目录需有
`adapter_config.json` 与 `adapters.safetensors`）。适配器只改清洗风格，不替代基座模型；不配置时只用基座。
仅 `mlx` 后端生效（`llama` 后端忽略）；路径无效时服务端会告警并自动回退基座，不影响清洗链路。

- **本仓库不提供训练语料与适配器权重**。私有语料、训练数据与适配器请放在仓库外目录，不要提交到仓库。
- 自备数据可用 `mlx_lm.lora`（Apple Silicon + MLX，`--mask-prompt`、`--grad-checkpoint`、
  `--clear-cache-threshold` 控制内存，`max-seq-length` 按样本长度裁剪）训练成上述目录格式，再填到 `DH_LLM_ADAPTER_PATH`。
- 处理窗口内模型后端在跑时，下一次请求会自动按新配置切换（改目录、清空/移除都生效）；窗口外模型未拉起时，下次拉起自动带上。

### 2.5 数据目录

```
~/Library/Application Support/DigitalHuman/
├── data/tenants/<租户>/digitalhuman.db
├── data/tenants/<租户>/audio/<日期>/
├── data/tenants/<租户>/corpus/<日期>/
├── data/backups/            自动快照，保留最近 7 份
├── models/                  ASR / VAD / 声纹 / 音频标签
└── llm-models/              Qwen3.5-4B-4bit
```

---

## 三、Android 端

### 3.1 构建

```bash
cd app
./gradlew :app:assembleRelease
```

**判据**：`app/build/outputs/apk/release/app-arm64-v8a-release.apk` 存在。

**签名**：需要 `keystore.properties` + `keystore/*.jks`（不入库）。没有的话会退到 debug 签名，**能装但不能覆盖升级**。

### 3.2 安装

```bash
tools/install-apk.sh app/build/outputs/apk/release/app-arm64-v8a-release.apk <设备序列号>
```

**不要直接 `adb install`**：裸装后应用停在 Android stopped 状态，广播收不到、采集服务不自启。脚本做了 `install -r` + `am start` 两步，还会唤醒屏幕解屏。

**判据**：
```bash
adb shell dumpsys package com.symi.digitalhuman | grep versionName
adb logcat -d | grep "recordLoop 开始"
```
两行都有输出才算装上且采集中。

### 3.3 配对

1. Mac 端「配对」界面复制 Token 与地址
2. 手机 App → 设置 → 填地址与 Token → 保存
3. 设置页副标题显示版本号，连接状态「已连接」即成功

> **未配对 / 服务端暂不可达时的后台稳定性（0.1.12 起）**：全新安装未填 Mac 地址，或所填局域网地址暂时不可达时，所有网络请求都在 IO 线程受控降级，不会抛出未捕获异常杀死 App；此时切页签、切其它 App、回桌面、横竖屏旋转、深浅色切换与熄屏锁屏均不影响常驻采集（实测数据见 `CHANGELOG.md` 0.1.12「验证」）。手动点「对话」借用麦克风结束后也会通过 `NonCancellable` 自动恢复主采集。

### 3.4 端侧模型（可选）

- **离线语音增强包**：设置 → 语音与角色 → 离线语音增强包 → 下载语音增强包（188 MB，解压 266 MB，SHA256 校验；占应用私有目录，无需存储权限）。安装后恢复 SenseVoice 高精度转写与本机声纹；未安装时基础轻量流式 ASR 仍可离线识别，声纹暂不可用。
- **精准语音包（0.5.0，可选）**：设置 → 语音与角色 → 精准语音包（Qwen3-ASR）→ 下载精准语音包（812 MB，解压 941 MB，SHA256 校验）。安装后离线转写优先走 Qwen3-ASR-0.6B（长段不吞字、静音无幻觉，精度最高）；冷加载约 1.5 GB，连续转写 native 超 2.2 GB 或满 8 段立即重建，空闲 60 秒自动整引擎释放；建议 ≥8 GB 内存且 ≥2.5 GB 可用存储的机型安装，低内存机型不建议。下载主源为 GitHub Release（经 gh-proxy），站点直链自动回退。
- **离线清洗 LLM**：需自行准备端侧 GGUF 模型并通过 `llama-server` 暴露本机 `127.0.0.1:1239`；未拉起时 App 自动回退规则清洗，不影响采集与文字稿生成。

---

### 3.5 可选 whisper.cpp 回退（Mac 本地配置，默认关闭）

适用场景：给主 ASR 链路加一道「语言守卫/故障回退」（例如 Fun-ASR-Nano 把中文偶发误判成日语假名时自动用 whisper 重转一次）。
它在 Mac 上按需起子进程运行、跑完立即退出，**不会增加常驻内存，也不改变 APK 体积与手机内存**。

1. 安装最新稳定版 `whisper-cpp`（MIT；本方案按 1.9.6 验证）：`brew install whisper-cpp`（已装则 `brew upgrade whisper-cpp`）。
2. 下载量化模型到本地数据目录（**不要放进仓库目录**）：
   - 推荐 `ggml-small-q5_1.bin`（约 181MB；实测峰值 RSS 约 528MB、8 秒语音约 1.1 秒转完）；
   - 下载地址：HuggingFace `ggerganov/whisper.cpp` 仓库 `ggml-small-q5_1.bin`（可用本地镜像/代理下载）。
3. 在本地 `env.local` 写入并重启服务：
   ```bash
   DH_WHISPER_BIN="/opt/homebrew/bin/whisper-cli"
   DH_WHISPER_MODEL="<本地模型目录>/ggml-small-q5_1.bin"
   # 可选护栏（均有默认值）：DH_WHISPER_TIMEOUT=120  DH_WHISPER_THREADS=4  DH_WHISPER_MIN_RMS=150
   ```
   也可在工作台「设置 → 转写」中直接填写保存（热生效）。
4. 验收命令（在 Mac 上手动跑一段中文 WAV 检查文本与退出释放）：`whisper-cli -m <模型路径> -l zh -np -t 4 -mc 0 <测试.wav>`。

---

## 四、桌面壳（Windows / Linux）

```bash
cd desktop
npm install
npm run tauri build
```

**前置**：Rust 工具链、Node 24+（CI 使用最新 LTS Node 26）。Windows 还需 WebView2 Runtime（Win11 自带）。

**注意**：MLX（`DH_LLM_BACKEND=mlx`）依赖 Metal，**只有 Apple Silicon 能跑**。
Windows / Linux / Intel Mac 可选两条路：
1. **本地 GGUF（llama.cpp）**：安装 `llama-server`（Windows 为 `llama-server.exe`）并准备 GGUF 模型，
   配置 `DH_LLM_BACKEND=llama`、`DH_LLM_SERVED_ID=<gguf 路径>`；程序会自动在 PATH 中查找，
   或通过 `DH_LLAMA_SERVER=<可执行文件路径>` 显式指定。
2. **云端 API**：工作台 → 设置 → 模型提供商，配置任意 OpenAI 兼容端点。

---

## 五、常见故障

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `curl` 报证书错误 | 自签证书 | 加 `-k` |
| `Errno 61 Connection refused` | 注入了 `HTTP(S)_PROXY`，截走了 127.0.0.1 | `--noproxy '*'` 或 unset 代理变量 |
| 手机上传了但服务端没数据 | 走 `_QUIET_ACCESS_PATHS`，2xx 不写 access 日志 | 查 `uploaded_segment.received_at` 与手机端 `status=SYNCED` |
| 装完 APK 不采集 | 裸 `adb install` 导致 stopped 态 | 用 `tools/install-apk.sh` |
| 处理不启动 | 处在定时窗口外 | `tools/agg-mode.sh status`，需要即时处理就切 `realtime` |
| 后台二三十分钟无内容，打开 App 后又出现 | 旧版暂停未冲刷 VAD / 暂停恢复后 VAD 状态错乱、系统后台静音麦克风、或窗口外原始稿被旧稿覆盖 | 升级到 `0.1.8` 及以上；在 Mac 工作台「手机诊断」页查看手机心跳、静音/卡死事件与时间轴空窗（无需手机在电脑旁） |
| 窗口外能看到段但看不到文字 | 服务端窗口外只落库不跑完整管线 | `0.1.8` 起手机本地 ASR 临时稿随段上传并即时拼入 `raw_transcript`；正式清洗与声纹分离仍在聚合窗口或达到批量大小时执行 |
| 播报没声音 | Ming 未装或 worker 超时 | 正常会自动回退 `say` 出声；Ming 首次冷启需数秒加载，后续每句热合成约 1.5～2.5 秒，空闲 120 秒自动退出释放内存（日志 `tts worker stopped` 属正常回收） |
| 内存占用高 | 实时模式下 mlx 常驻约 1.6GB | 平时用 `tools/agg-mode.sh window` |

---

### 5.1 远程定位手机采集问题（手机不在电脑旁）

`0.1.8` 起手机在局域网模式下每 30 秒通过既有的鉴权上传通道（局域网或外网中转）向 Mac 发送心跳与运行事件：

1. 打开 Mac 菜单栏应用「工作台」（自动注入 Token），或在浏览器打开 `https://<Mac地址>:8766/console` 输入配对 Token。
2. 切到「手机诊断」页签：
   - **手机卡片**：显示采集是否在跑、最近心跳时间、最近落盘段距现在多久、声压电平 dBFS、是否被系统静音、是否加入电池优化白名单、
     待上传积压与进程内存；异常项用琥珀色/红色列出。
   - **时间轴空窗**：列出近 24 小时相邻段间隔超过 10 分钟的时间段。若空窗前后 `session_id` 未变而 `src_seg_id` 连续递增，
     且手机心跳持续正常，结合当时是否有 `MIC_SILENCED` 或 `CAPTURE_AUDIO_STALLED` 日志即可判断是系统静音还是环境安静。
   - **运行日志**：来自手机本地 `service_event` 表的增量事件（启动/停止/暂停恢复/静音/卡死重启/前台化被拒等），不含说话文本。

Android 端防漏人参数（代码单一来源）：VAD 连续讲话最长 `30s` 强切；最短落盘段 `MIN_SEGMENT_MS=800`（合并缓冲目标 1.5s、静音 2.5s 超时冲刷）、
合并间隔上限 3.5s、段平均电平下限 `90`。若现场人声远场偏弱仍偶发漏段，可在 Mac 查看「手机诊断」中的 `rms_dbfs` 是否持续低于 `-40 dBFS`。

---

### 5.2 团队 OTA 自动推送升级（0.1.10 起）

团队手机升级到 **`0.1.10` 及以上**后，后续版本迭代不再需要电脑下载或 ADB：

1. 管理员在 Mac 菜单栏「工作台 → 手机诊断 → 团队版本推送升级（OTA）」选择正式签名的 APK，确认「启用团队推送」与「手机校验完成后自动提示安装」，点「上传 APK 并发布」。
2. 服务端自动解析 APK 的真实版本号并流式计算 SHA256，最多保留最近 2 个安装包，不会占满磁盘。
3. 团队手机在 30 秒心跳内自动收到指令（或打开 App 时立即检查）：
   - 若用户关闭了「移动网络下也上传」，手机仅在 Wi-Fi 下自动下载；断点中断会自动续传。
   - 下载完成后先验 SHA256，再验签名证书与已安装应用一致，不符自动删除并报错到「手机诊断」页。
   - App 在前台直接弹出系统安装框；在后台则在通知栏显示「团队新版已准备好」，成员点通知即可安装。
   - 同版本 30 分钟内不重复提醒；也可在工作台填目标 `install_key` 先小范围灰度推送，验证后再留空推全体。
4. 权限说明：Android 声明 `REQUEST_INSTALL_PACKAGES` 仅用于安装本系统签发的升级包；首次安装若系统提示「允许安装未知应用」，允许一次即可。非 root 普通安卓设备最后一步系统「安装」确认必须由成员点击。

---

## 六、运维命令

```bash
tools/agg-mode.sh status      # 处理模式与真实生效状态
tools/agg-mode.sh realtime    # 上传即处理
tools/agg-mode.sh window      # 定时 + 攒批

tools/health-check.sh         # 健康快照（进程 / 端口 / 内存 / 段数）
server/ctl.sh {start|stop|status}   # 服务端进程管理
```

**重启服务**（改完 Python 需重启才生效）：

```bash
# 推荐：通过 LaunchAgent 平滑重启（安装过登录项时）
launchctl kickstart -k gui/$(id -u)/com.symi.digitalhuman

# 或退出壳后重新打开（壳启动时会按本应用端口/pid 精确清理孤儿）
osascript -e 'quit app "数字人服务"'; sleep 2; open -a "数字人服务"
```

---

## 七、macOS 签名与公证

### 两者不是一件事

| | 签名（codesign） | 公证（notarize） |
| --- | --- | --- |
| 用什么 | **Developer ID 证书**（本机钥匙串） | **Apple ID + App 专用密码**（notarytool profile） |
| 做什么 | 给包盖身份章 | 上传给 Apple 云端做恶意软件扫描，签发「票」 |
| 没有会怎样 | Gatekeeper 直接拒绝 | 首次打开提示「无法验证开发者」，需右键 → 打开 |

**凭据不要写进仓库**，请使用你自己的钥匙串与本地环境变量或私密配置目录：

- 签名身份用 `security find-identity -v -p codesigning` 查询，形如
  `Developer ID Application: <你的姓名或组织名> (<Team ID>)`；
- 公证密码通过环境变量传给脚本（例如 `DH_NOTARY_APPLE_ID`）。
  不要提交个人邮箱、Team ID、API Key 或 app-specific password。

### 命令

```bash
cd macapp
DH_SIGN_IDENTITY="Developer ID Application: <你的姓名或组织名> (<Team ID>)" \
  ./Scripts/build.sh --sign
./Scripts/make-dmg.sh
DH_NOTARY_PROFILE=<你的 notary profile> ./Scripts/notarize.sh dist/数字人服务-X.Y.Z.dmg
```

### 完整的重打与公证顺序

`Scripts/build.sh` 的内部顺序是「构建 → 自检 → **装到 /Applications** → 签名」，
也就是**装进系统的那份是签名前的副本**，签名与装订都只作用于 `dist/` 里的副本。
直接重启会跑在一个未签名的 app 上。

正确的完整顺序（app 与 dmg **两段**公证）：

```bash
cd macapp

# 1) 构建 + 签名（产出 dist/数字人服务.app，已签名）
DH_SIGN_IDENTITY="Developer ID Application: <你的姓名或组织名> (<Team ID>)" \
  ./Scripts/build.sh --sign

# 2) app 打包 zip 提交公证（notarytool 不接受 .app）
ditto -c -k --sequesterRsrc --keepParent "dist/数字人服务.app" \
  "dist/.notarize-tmp/数字人服务-X.Y.Z.zip"
xcrun notarytool submit "dist/.notarize-tmp/数字人服务-X.Y.Z.zip" \
  --keychain-profile <你的 notary profile> --wait --timeout 30m
xcrun stapler staple "dist/数字人服务.app"

# 3) 重新打 dmg（从已装订的 app）→ 提交公证 → 装订
./Scripts/make-dmg.sh X.Y.Z
xcrun notarytool submit "dist/数字人服务-X.Y.Z.dmg" \
  --keychain-profile <你的 notary profile> --wait --timeout 30m
xcrun stapler staple "dist/数字人服务-X.Y.Z.dmg"

# 4) 用装订后的 app 替换 /Applications，再重启
rm -rf "/Applications/数字人服务.app" && ditto "dist/数字人服务.app" "/Applications/数字人服务.app"
launchctl bootout gui/$(id -u)/com.symi.digitalhuman
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.symi.digitalhuman.plist
```

**第 3 步的「重新打 dmg」不能省**：先打 dmg 再公证 app 的话，
dmg 里装的是没票的 app，从 dmg 拖出来双击会被 Gatekeeper 拦。

### 踩过的硬坑

1. **site-packages 里的无扩展名可执行文件**（如 `torch_shm_manager`、`protoc-*`）
   不匹配 `*.so/*.dylib` 规则时会被公证判 Invalid。`sign.sh` 已加 Mach-O 兜底签名。
2. **大 dmg 上传会断**（`NWError 54 Connection reset by peer`）。notarytool 不支持续传，
   网络差时重试；公证本身很快，慢的通常是上传。
3. 崩掉的上传在 Apple 侧可能已经完成，先 `notarytool history` 查看是否已有 Accepted 记录，避免重复提交。
4. GitHub Release 资产名不接受非 ASCII：中文会被剥成空串。Release 上的包统一用 ASCII 名
   （如 `DigitalHumanService-X.Y.Z-macos-arm64.dmg`），本地构建产物仍可保持中文名。
5. 校验 Release 资产时应使用 `browser_download_url` 而非 API asset `url`（后者返回 JSON 包装）。
6. `spctl --type install` 对 dmg 报 rejected 是正常的（签名在内层 app 上）；
   dmg 的判据是 `stapler validate`，app 的判据是 `spctl -a -t exec`。

---

## 八、部署后验证

```bash
# 版本一致
bash tools/check-version.sh

# 服务健康（本地自签证书加 -k）
curl -sk --noproxy '*' https://127.0.0.1:8766/v1/health

# 单元测试
PYTHONPATH=server python3 -m unittest discover -s server/tests

# 模型服务的本地 LLM（可选）
tools/agg-mode.sh status
```

各项均通过即视为部署完成；详细接口与参数说明见 [`server/README.md`](../server/README.md)。
