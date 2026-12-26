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
| `speaker_ecapa.onnx` | 声纹（说话人分离） | 小 | speechbrain |
| `silero_vad.onnx` | 语音活动检测 | 2.2M | 仓库已含（`app/app/src/main/assets/`） |
| `audio_tagging` | 非人声过滤 | 247M | YAMNet / AST |
| `Qwen3.5-4B-4bit` | 文本清洗 / 日报 / 对话 | 2.9G | HuggingFace（mlx-community） |
| `ming-3.0-tts-0.5b-mlx` | 语音播报（可选） | 1.5G | HuggingFace（inclusionAI） |

**判据**：`ls ~/Library/Application\ Support/DigitalHuman/models/` 能看到上表目录。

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

### 2.4 数据目录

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

### 3.4 端侧模型（可选）

若希望手机端离线清洗，需要自行准备端侧 GGUF 模型并通过 `llama-server` 暴露本机 `127.0.0.1:1239`；未拉起时 App 自动回退规则清洗，不影响采集与文字稿生成。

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
| 播报没声音 | Ming 未装 | 正常，会退回 `say`；检查系统音量 |
| 内存占用高 | 实时模式下 mlx 常驻约 1.6GB | 平时用 `tools/agg-mode.sh window` |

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
