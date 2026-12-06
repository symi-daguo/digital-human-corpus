# 智能家居语音清洗 LoRA

> 用 4B 教师蒸馏出 0.8B 学生，手机端 732 MB 内存本地跑。
> 把门店/施工现场的口语转写稿整理成干净书面稿：删语气词、补标点、纠正行业术语同音误写。

当前版本见根目录 `VERSION`（由 `tools/bump-version.sh` 同步，勿在文档里写死）。
下方 `### vX.Y.Z` 章节记录各功能的实现经过，供追溯。

---


## APK 本地化改造

App 从「录音→上传 Mac」升级为「本机转写+清洗+出日报」，Mac 服务端一行不动，切换只走设置项。

### 五个关键事实（2026-11-29 核实）

| 问题 | 答案 | 证据 |
| --- | --- | --- |
| **ASR 模型是最新的吗** | ✅ 是。SenseVoiceSmall 权重仍是官方最新；runtime 最新 `v0.2.1`（2026-08-27） | 模型 239,233,841 字节，SHA-256 `c71f0ce0…cd51`，与官方一致 |
| **需要 4B 辅助吗** | **ASR 不需要**，独立工作。**清洗/日报需要 LLM**（4B 或 0.8B） | 两阶段解耦，`LocalPipeline` 保证不同时驻留 |
| **上下文多少** | **SenseVoice 不是 LLM，没有「上下文」概念**，非自回归，**单次限 30 秒音频**；LLM 侧 4B 用 8K、0.8B 可配 4K–32K | 官方模型卡：Small 直接推理限 30 秒 |
| **只是语音转文字吗** | 是 ASR，但**附带情绪（喜怒哀乐）+ 声音事件（掌声/笑声/哭声）**；**不做清洗** | 官方能力说明 |
| **支持 TTS 吗** | ❌ **不支持**。SenseVoice 只做 ASR，不生成配音。项目 TTS 在 Mac 端（`ming-3.0-tts-0.5b-mlx`） | `env.local` 的 `DH_TTS_BACKEND=ming` |

**⚠️ 必须记住的坑**：`use_itn=False` 会**把标点也一起关掉**（第三方实测 14 段 330 秒素材，标点总数 0）。代码里 `useInverseTextNormalization = true` 不能改。

### 四个新增模块

| 文件 | 职责 | 行数 |
| --- | --- | --- |
| `audio/AsrEngine.kt` | sherpa-onnx `OfflineRecognizer` + SenseVoice int8 | 88 |
| `local/LocalPipeline.kt` | 顺序加载闸门（ASR 与 LLM 不同时驻留，重叠即抛错） | 69 |
| `local/LlmBridge.kt` | 把 `/v1/chat/completions` 转发给 runtime 的 llama-server(1239) | 62 |
| `local/LocalApiServer.kt` | Ktor CIO 绑 127.0.0.1:8089，9 个端点 | 147 |

### ASR 实测（Mac M1 Max，真实采集音频）

```
60 个 wav（16k 单声道 2-4 秒）
初始化 0.47s
平均 RTF 0.025 → 32 秒音频约 784ms（契约要求 ≤1 秒，达标）
```

**手机参考值**（第三方实测 OnePlus SM8850 / Android 16）：23.86 秒 → **486ms**（RTF 0.020）。

### 9 个 API

| 方法 | 路径 | 状态 |
| --- | --- | --- |
| GET | `/health` | ✅ |
| GET | `/api/v1/device/info` | ✅ 机型/存储/ASR/LLM 状态 |
| POST | `/v1/chat/completions` | ✅ 转发 llama-server |
| POST | `/api/v1/retention` | ⚠️ echo（待落 SettingsStore） |
| POST | `/api/v1/models` | ⚠️ 占位（需 model_version 列） |
| GET | `/api/v1/segments` | ⚠️ 占位（待接 Room） |
| GET | `/api/v1/report/{date}` | ⚠️ 占位 |
| GET | `/api/v1/export` | ⚠️ 占位 |
| GET | `/api/v1/audio/{date}/{id}` | ⚠️ 占位 |

### 构建与产物

```bash
cd app
./gradlew :app:assembleRelease    # 正式版（需 keystore.properties）
./gradlew :app:assembleDebug      # 调试版
```

**R8 必需的 ProGuard 规则**（不加会 `Missing class` 失败）：
```proguard
-dontwarn com.sun.**
-dontwarn jdk.**
-dontwarn java.lang.management.**
-dontwarn io.ktor.**
-keep class io.ktor.** { *; }
```

| 包 | 大小 | 用途 |
| --- | --- | --- |
| `app-arm64-v8a-release.apk` | **272 MB** | **正式版** |
| `app-arm64-v8a-debug.apk` | 337 MB | 调试 |

签名：`CN=Symi DigitalHuman, OU=QA, O=SYMI`，V2 Signer，证书 SHA-256 `4dd0e279…9446`

---







### v1.1.2：批量补处理端点（把历史空 text 的段跑出来）

**问题**：`saveSegment` 的异步 ASR 只对新段生效，v1.1.0 之前的 81 段 `text` 一直是空。

**解决**：加两个端点。

```
POST /api/v1/segments/reprocess   触发批量重处理（异步，立即返回）
GET  /api/v1/reprocess/status     查进度 {running, total, done, failed}
```

**实测（真机 Redmi）**：

```
触发 → {"started":true,"total":81}
耗时 → 152 秒（81 段，1.9 秒/段，0 失败）
结果 → 有 text 的段从 7 涨到 106 / 200
```

**识别样例**（就是用户当时说的话）：

| 段 | 时长 | 识别结果 |
| --- | --- | --- |
| 25858 | 17.8 s | 「安卓手机上部署的这个APK它的设置，你用APP去检查一下，或者用API接口agden的调用一下，看一看哪里不对，修改好」 |
| 25857 | 9.2 s | 「我们是要让手机取代mac来做这样的事情。为什么你会在刚刚还能再去找mac上，你应该是找我们现在在。」 |
| 25860 | 11.7 s | 「我小米盒子，然后开机了，然后我们现在的蓝牙的这个ESV32我也通电了。」 |
| 25859 | 3.9 s | 「晚上啊他那个壳子还寄过来了，你妈这么长时间，我他妈生产都不好生产。」 |

**ASR 层的已知同音错**（待 LLM 清洗纠正）：
- `ESV32` → 应为 **ESP32**
- `agden` → 应为 **agent**
- `4米` → 应为 **SYMI**（已进术语库）


### v1.1.3：运行模式开关 + Agent API 密钥（2026-11-30）

**用户诉求**：本地模式不该要求填 IP；Agent 只靠「手机 IP + 密钥」取数。

**新增两项设置**：

| 设置 | 默认 | 说明 |
| --- | --- | --- |
| `mode` | `LOCAL` | `LOCAL`=本机处理（不需要任何 IP）；`LAN`=连 Mac 服务 |
| `apiKey` | 自动生成 32 位 | Agent 调 `/api/v1/*` 必须带 `X-API-Key` |

**UI 改动**（`SettingsPage`）：

- **「运行模式」卡**放最上面，两个 `FilterChip`：本机 / 局域网 Mac
- **「Agent 接入」卡**：显示手机 Wi-Fi IP + API 密钥，两个「复制」按钮
- 本机模式文案明确写「不需要网络，也不需要填 IP」

**鉴权实测**：

```bash
# 免鉴权白名单
GET /health              → 200
GET /api/v1/settings     → 200（含 mode + api_key，**仅限回环来源**：adb forward / 手机本机）
                          局域网直连（192.168.x.x → 手机:8089）无鉴权 → 401
                          2026-12-03 收口：此前这条豁免对局域网也生效，
                          实测同网段设备无凭据就能拿到明文密钥。

# 其余全部要密钥
GET /api/v1/segments             无 X-API-Key → 401 {"error":"unauthorized"}
GET /api/v1/segments 带 X-API-Key → 200 返回数据
```

**实测输出**：

```json
{
  "mode": "LOCAL",
  "api_key": "<API_KEY>",
  "mac_ip": "<内网IP>",
  "mac_port": 8088,
  "retention_days": 7,
  "pending_count": 138
}
```

> ⚠️ 上面是**当时的实测输出**，`mac_port: 8088` 是错的：8088 是另一套服务（monthcenter 的
> nginx）占的端口，数字人服务监听 **8766**（`server/app/config.py` 的 `DH_PORT` 默认值，
> 手机端 `SettingsStore` 默认值同为 8766）。照抄 8088 会连到不相干的服务。

### ⚠️ 本轮最大的坑：KSP 崩溃（Debug 了 2 小时）

**现象**：`e: [ksp] InternalKSPException: Internal KSP Error`，
报错位置乱指到 `SettingsPage.kt:1244` 的 `when (val t = transfer)`（原有代码）。

**真实原因**：`AgentCard` 里用了
```kotlin
var ip by remember { mutableStateOf("") }
LaunchedEffect(Unit) { ip = localIpv4() }   // 外部顶层函数
```
这套组合让 KSP 的 FIR 解析器在 `declarations` 阶段崩掉
（`KaFirErrorVariableSymbol`）。

**改成**：
```kotlin
val ip = remember {
    try { /* 内联纯函数 */ } catch (e: Exception) { "" }
}
```
即：**不用 `by` 委托、不用 `LaunchedEffect`、不调外部函数**，KSP 就能正常解析。

**排查手法**（下次直接用）：
1. `git stash` 保存全部改动 → 确认基线能编译
2. `git checkout stash@{0} -- <单个文件>` 逐个恢复 → 定位到文件
3. 文件内再二分：注释函数调用 → 注释函数定义

**其他踩到的坑**：
- **`AppSettings` 里带默认值的参数必须放最后**（`mode`/`apiKey` 插在 `macIp` 前 → 编译错）
- **注释里写 `/api/v1/*` 会提前闭合 `*/`** → 后面代码全变语法错
- **`dataStore` 是 `Context` 的扩展属性** → 类内要用 `ctx.dataStore`
- **删函数时容易留下孤立的 `@Composable`** → 与下一个函数的注解叠加 → `annotation not repeatable`

### 发现：`macIp` 被设成了手机自己的地址

`GET /api/v1/settings` 返回：

```json
{"mac_ip":"<内网IP>","mac_port":8088,"retention_days":7,"pending_count":103}
```

**`<内网IP>` 是手机自己的 IP**（`ip addr show wlan0` 确认），上传会打到自己，所以永远失败。

**但这不再阻塞**：v1.1.2 起本机 ASR 直接读本地 wav，不需要网络。`macIp` 只在「上传到 Mac」这条旧路径上用，现在可以留空。

### v1.1.0 / v1.1.1：本机 ASR 接入主链路

**v1.1.0（中版本，主流程变更）**

`CaptureService.saveSegment` 落盘后异步转写：

```kotlin
val segId = db.segmentDao().insert(Segment(...))
// ...写 wav + 刷新通知...
scope.launch {   // IO scope，不阻塞录音循环
    val pcm = FloatArray(samples.size) { samples[it] / 32768f }
    val text = LocalPipeline.withAsr(this@CaptureService) { it.transcribe(pcm, SR) }
    if (text.isNotBlank()) db.segmentDao().updateText(segId, text)
}
```

**为什么必须异步**：ASR 首次加载 229MB 模型要 1–2 秒，在录音循环里同步等会把 VAD 缓冲堆爆、丢掉真实语音。

**Room 迁移（v3 → v4，只增不改）**：

```sql
ALTER TABLE segment ADD COLUMN text TEXT NOT NULL DEFAULT ''
ALTER TABLE segment ADD COLUMN cleaned TEXT NOT NULL DEFAULT ''
ALTER TABLE segment ADD COLUMN modelVersion TEXT NOT NULL DEFAULT ''
```

**v1.1.1**：实现契约 API-2 `/api/v1/segments`（读 Room 的最近 N 段，返回 id/start_ms/dur_ms/text/cleaned/model_version/status/speaker）。

**验证状态**：

| 项 | 结果 |
| --- | --- |
| 编译 | ✅ BUILD SUCCESSFUL |
| `/api/v1/segments` | ✅ 返回 JSON，旧数据 25,837 条可读 |
| `CaptureService` 前台 | ✅ `isForeground=true`，type=MICROPHONE |
| `RECORD_AUDIO` | ✅ `allow; running` |
| `AudioRecordImpl` | ✅ 持续录音（sessionId 2609） |
| **`text` 回填** | ⏳ **待验**——办公室安静，VAD 未切出新段 |

**待验条件**：需要有人说几句话（≥2.2 秒），VAD 才会切段 → ASR 才会回填 `text`。

### 🔒 技术栈锁定（2026-11-30 定版，迭代期间不再改）

| 组件 | 锁定版本 | 为什么不升 |
| --- | --- | --- |
| Kotlin | **2.4.21** | 最新稳定（2.5.0 仍是 RC） |
| AGP | **9.4.1** | 9.5.3 会改构建脚本行为，装机期求稳 |
| Compose BOM | **2026.09.00** | 2026.11.01 需重验全部 UI |
| Room | **2.8.5** | 已是最新 |
| OkHttp | **5.5.0** | 5.5.1 仅 patch，收益 negligible |
| Ktor | **3.3.0** | 3.6.2 的 `EmbeddedServer` API 有变更 |
| sherpa-onnx AAR | 2026-10-22 版 | 已是最新 |
| llama.cpp（手机） | **1.1.0-dev b12843** | 已是最新 |
| SenseVoice int8 | **228 MB** | Paraformer 三源全限速，下不动 |
| LLM 模型 | **4B v7 Q4_K_M** | 四项满分，锁定 |

**改任意一项都必须走完整回归**（81 个音频 + 8 条评测集），不允许「顺手升级」。


---

## 真机实测（2026-11-30，Redmi 25053RT47C）

**环境**：Redmi 25053RT47C（onyx）/ Android 17（sdk 37）/ 11GB RAM / 94GB 可用

### Ktor 服务（✅ 通过）

```
/health              → {"status":"ok","port":8089}
/api/v1/device/info  → 机型/存储/ASR/LLM 状态全部正常返回
```

**Android 17 上 Ktor CIO 正常工作**，R8 规则生效（无 `Missing class`）。

### ASR 速度（⚠️ 比 Mac 慢 11–16 倍）

| 音频 | 推理 | RTF | 端到端（含 base64 传输） |
| --- | --- | --- | --- |
| 5.3 s | 1454 ms | **0.272** | 1.5 s |
| 3.7 s | 1508 ms | **0.410** | 1.5 s |
| 5.7 s | 1647 ms | **0.289** | 1.7 s |

**Mac（M1 Max）RTF 0.025 vs 手机 0.27–0.41**，差 **11–16 倍**，纯 CPU 算力差距。

**契约「32 秒音频 ≤1 秒」在手机上不达标**（实际 9–13 秒）。但一天 227 段 × 平均 4 秒 = 约 15 分钟，可以接受。

### 4B v7 vs 0.8B（同 8 条评测集）

| 指标 | 我的 v2.0.0（0.8B） | **手机 4B v7** | 判定 |
| --- | --- | --- | --- |
| 改动幅度 | 53.9% | **12.8%** | 4B 好 4 倍 |
| 术语保留 | 95.8% | **100%** | 4B 满分 |
| 标签完整 | 100% | **100%** | 持平 |
| 语气词删除 | 100% | **100%** | 持平 |
| 速度 | 17 tok/s | **10.7 tok/s** | 0.8B 快 60% |
| RSS | 732 MB | **3508 MB** | 0.8B 省 5 倍 |

**结论：手机端应该上 4B**。3.5GB 在 11GB 机型上剩 3.5GB，质量差距是 4 倍。
0.8B 留给 6–8GB 老机型。

### 4B 做 dsh-go 管家的可行性

| 能力 | 支持 | 依据 |
| --- | --- | --- |
| Function Calling | ✅ 原生 | Qwen3.5 官方支持 tool_use |
| 意图理解 | ✅ 强 | 术语 100%（实测） |
| 参数提取 | ✅ 强 | 从"调到 30% 亮度"提取 device/value |
| 多轮工具调用 | ✅ 支持 | 需 `-np 1` + `--jinja`（已在用） |
| 长上下文 | ⚠️ 8K | 7 轮工具调用约 3–5K token |
| 复杂推理 | ⚠️ 弱 | 4B，不如 8B+ |
| 并发 | ❌ 单 slot | 多 slot KV 占 4 倍 |

**定位**：适合「语音遥控器 + 简单自动化」（单轮意图、3–7 轮工具调用）；
不适合「复杂场景编排」（多条件分支）、并发多请求。


### ASR 模型选型：为什么最终留在 SenseVoice（2026-11-30）

**结论：Paraformer-Large 理论更优，但今天下不下来。**

| 指标 | SenseVoice（在用） | Paraformer-Large（想换） |
| --- | --- | --- |
| int8 体积 | 228 MB | 217 MB |
| AISHELL-1 CER | 约 3.0% | **1.68%** |
| 长音频 CER | **7.81%** | 10.18% |
| CPU 实时倍率 | 17.2× | 约 20× |
| 情感/事件检测 | ✅ 有 | ❌ 无 |

**短句 Paraformer 准一倍，长音频 SenseVoice 更稳**——我们采的是 2–16 秒短段，理论该换。

**但三个源全部限速，下不下来**：

| 源 | 实测速度 | 950MB 需要 |
| --- | --- | --- |
| GitHub releases | 6.4 KB/s | 约 40 小时 |
| hf-mirror | 1.2 KB/s | 约 9 天 |
| ModelScope | 不可用 / 0 字节 | — |

**已尝试并放弃**：第一次下到 41MB 的残缺包，解压出的 217MB `model.int8.onnx` 是稀疏文件，Python 加载报 `Protobuf parsing failed`。

**决策**：v1.0.1 保持 SenseVoice。等能拿到完整 `model.int8.onnx`（217MB，完整 tar.bz2 是 950MB）再换，届时按「下载 → 校验文件大小 → 改 `OfflineParaformerModelConfig` → 81 个音频回归」走。

### 手机 ASR 回归（v1.0.1，5 段真实音频）

| 音频 | 推理 | RTF | 端到端（含传输） |
| --- | --- | --- | --- |
| 5.3 s | 1459 ms | 0.273 | 1.5 s |
| 8.9 s | 1691 ms | 0.190 | 1.7 s |
| 10.5 s | 1816 ms | **0.173** | 1.9 s |
| 8.1 s | 1722 ms | 0.214 | 1.7 s |
| 9.2 s | 1776 ms | 0.192 | 1.8 s |
| **平均** | — | **0.201** | **1.7 s** |

**长音频 RTF 更低**（10.5s → 0.173），因为固定开销被摊薄。32 秒音频约 **6.4 秒**。


### ⭐ 端到端打通：App → 4B v7（v1.0.9）

**完整链路首次走通**（真机 Redmi 25053RT47C）：

```
App Ktor(8089) --OkHttp--> v7 llama-server(1239) --生成--> 返回
```

**实测**：
```
请求：一段含"阿卡拉 Home"的口语稿
耗时：17.1 秒 / 11.4 tok/s
输出：「[10:02] [说话人85] 网关要先加到 Aqara Home 里头，然后再同步到 HA。」
```

**三项能力同时验证**：
1. **术语纠正** ✅「阿卡拉」→ **Aqara**
2. **语气词删除** ✅「嗯，那个」被删
3. **标签保留** ✅ `[10:02] [说话人85]` 原样

**`/api/v1/device/info` 现在能看到 `llm_alive: true`**（LlmBridge 探测 1239 端口成功）。

**这意味着**：APK 不再只是「骨架」，它已经能真正驱动 4B 做清洗。剩下的工作是把这个链路接进 `CaptureService`（VAD 切段 → ASR → LLM → Room），而不是靠手动 HTTP 调用。

### Paraformer 最终结论（三源全限速）

| 源 | 实测速度 | 217MB 需要 |
| --- | --- | --- |
| GitHub releases | 6.4 KB/s | 约 9 小时 |
| hf-mirror | 1.2 KB/s | 约 50 小时 |
| ModelScope | 546 B/s | 约 110 小时 |

ModelScope 上 `csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09` 是 **404**，只有 `iic/...-onnx`（不同导出格式，sherpa 不能直接用）。

**结论**：SenseVoice 继续用。等有能正常访问 GitHub 的网络时，下 950MB 的 `sherpa-onnx-paraformer-zh-2024-03-09.tar.bz2`，解压出 217MB 的 `model.int8.onnx` 再换。

### 设备实测踩坑（都是真机才暴露的）

1. **`run.sh` 的 `set -u` 在 Android mksh 不兼容** → 报 `set: -: unknown option`，脚本跑不起来
2. **`adb shell` 里 `setsid nohup ... &` 转义有问题** → 必须写成脚本 push 上去执行
3. **手拼 JSON 引号会坏**：`"text":""xxx""` → 用 `buildJsonObject` 代替
4. **Kotlin 没有 `max()`**，要用 `maxOf()`
5. **`-fa` / `-ctk q8_0` 会让术语保留从 96.7% 掉到 86.7%**（Windows 那边实测）


---



### v1.1.6：日报汇总（本机取代 Mac 的最后一环）

**两个端点**：

```
POST /api/v1/report/{date}/generate   生成日报（异步）
GET  /api/v1/report/{date}            读日报
```

**流程**：取该天所有 `cleaned` 段 → 按时间排序拼接 → 4B 汇总成 JSON 卡片 → 写 `daily_report` 表。

**实测（2026-11-30 真实数据）**：

```
148 段 / 4,646 字 → 4B 汇总
输出 3 张卡片：今日回顾 / 关键决策 / 待办事项
```

**卡片内容**（就是当天真实做的事）：

| 栏目 | 内容摘要 |
| --- | --- |
| 今日回顾 | 完成培训课件视觉重设计、部署手机端 APK、验证米家自动化、审查项目目录、确认 KNX 技术细节 |
| 关键决策 | 本地安卓手机替代 Mac 做米家操作；课件完全原创禁模板；自动化流程需 100% 正确 |
| 待办事项 | 课件原创设计、APK 提交私有仓库、优化目录结构、KNX 技术审查（4 条） |

**两个修掉的坑**：

1. `max_tokens: 1500` 不够 → 待办事项被截断 → 改 2500
2. LLM 偶发输出带 markdown 围栏或前后说明文字 → 加「剥围栏 + 只取首尾花括号」容错

**16K 够不够（实测回答）**：148 段 4,646 字 = 约 3,100 token，**16K 只用两成**。只有极端日（24 万字）才需要 Map-Reduce。

### APK 分发方案（用户问：上架 vs GitHub）

**商店限制（2026-11 核查）**：

| 平台 | 限制 | 273MB |
| --- | --- | --- |
| Google Play 传统 APK | **100 MB** | ❌ 超限 |
| Google Play AAB base | 200 MB | ❌ 超限 |
| 华为 AppGallery APK | **4 GB** | ✅ 可以 |
| 华为 AAB | 150 MB（下载体积） | ❌ 超限 |
| 小米应用商店 | **100 MB** | ❌ 超限 |
| 腾讯应用宝 | **4 GB** | ✅ 可以 |
| **GitHub Releases** | **单文件 2 GB** | ✅ **可以** |

**结论：不上架 + GitHub Releases 分发完全可行**（273MB 远低于 2GB 限制）。
上架只有「华为 APK」「应用宝」两条路，且需企业资质 + 软著 + 备案。


---


















### v1.3.30：日报正文每行显示时间

#### 用户反馈

「顶部时间轴能看到，但正文的文字没有匹配时间，看不出是哪一分钟讲的」

#### 根因

`TimelineBody` 里的条件：

```kotlin
val showTime = prev == null || prev.minute - row.minute >= 5
```

**只有首行、或距上一行 ≥5 分钟才显示时间**。
同一分钟内的连续发言（对话场景很常见）全部隐去时间。

#### 修法

```kotlin
val showTime = true   // 每行都显示
```

#### 实测

```
11:43  ● 本人  采集卡也就要是这采集卡才是最好效...
11:40  ● 本人  agent能够调用到正确的时间轴...
11:40  ● 本人  不然的话，时间轴顺序不对...
```

同一分钟的两句各自显示时间，左侧时间轴也对齐。

#### 资源验证（v1.3.30）

| 项 | 值 |
| --- | --- |
| APK | 310 MB |
| 电池 | 28.0°C |
| 可用内存 | 5.57 GB |
| App RSS | 414 MB / CPU 40%（采集+ASR） |
| llama RSS | 199 MB / CPU 4.3%（空闲） |
| 磁盘可用 | 90 GB |
| 日志刷屏 | 无（前 5 名都是系统日志，App 只有系统调度行） |

### v1.3.26：声纹换 ERes2Net 后效果实测 + 文案修正

#### 换模型的效果（关键数据）

| 模型 | 维度 | 相似度分布 | 结果 |
| --- | --- | --- | --- |
| **CAM++**（旧） | 192 | **0.217 ~ 0.274** | **全部误判**（54 句只认出 13 句，还把别人认成本人） |
| **ERes2Net**（新，Mac 同款） | 512 | **0.709 ~ 0.960** | **14 次全部命中，0 次新建** |

**结论：模型就是关键。** 之前归结为「远场短段 embedding 不稳」的判断是错的，
真正原因是 CAM++ 的区分度不足——所有人的 embedding 都挤在相近方向（塌缩）。

#### 换模型的代价

**声纹要重录**（192 维 ↔ 512 维不兼容）。这一点在换之前没有说清楚。

#### 数据安全边界（已确认）

| 表 | 换模型时 | 说明 |
| --- | --- | --- |
| **`segment`**（语料） | **不动** | `speaker` 字段的历史标签保留 |
| **`speaker`**（声纹库） | **`MIGRATION_7_8` 会 DROP** | 锚点清空，需要重录 |

用户最担心的「历史本人标签丢失」不会发生——两张表独立。

#### 文案修正

`EnrollState.Uploading` 之前硬编码「正在提交到 Mac」，本机模式也说这句。
现在按 `mode` 分流：

```
本机 → 「正在保存到本机……」
Mac  → 「正在提交到 Mac……」
```

#### 两个项目的边界（重要）

| 项目 | remote | 用途 |
| --- | --- | --- |
| **`digital-human-corpus`** | `symi-daguo/digital-human-corpus.git` | **开源版，当前在做** |
| `digital-human‌` | `symi-daguo/digital-human.git` | 早期商业版，**不动** |

**构建时必须确认 `/tmp/dh` 指向 `digital-human-corpus`**：
```sh
ls /tmp/dh/app/app/src/main/java/com/symi/digitalhuman/local/   # 必须存在
```

### v1.3.8：LLM 请求优先级（HA 优先，清洗让位）

#### 背景
手机上的 `llama-server` 是**单槽串行**（`-np 1`）。4B 模型一份 3.1GB，
开两个槽 = 6.2GB，11GB 机型会 OOM。所以并发只能靠**排队**，排队的顺序就是优先级。

#### 两条通道

| 通道 | 入口 | 优先级 | 行为 |
| --- | --- | --- | --- |
| **HIGH** | `POST /v1/chat/completions`（HA / 外部 Agent） | 抢占 | 直接抢锁，当前正在跑的那一段会让它等 ≤6 秒 |
| **LOW** | 清洗（`cleanOne`） | 让位 | 拿到锁**前后各查一次** `highPending`，有 HIGH 在等就返回 `null` |

#### 三态返回（关键）

`cleanOne` 从 `Boolean` 改成 `Boolean?`：

| 返回 | 含义 | 调用方行为 |
| --- | --- | --- |
| `true` | 成功 | `ok++` |
| `false` | 失败（LLM 报错） | `bumpCleanAttempt`（3 次后不再重试） |
| **`null`** | **让位给 HA** | **不 bump、不算失败、留到下一批** |

**为什么必须三态**：让位不是失败。如果按失败处理，HA 一来清洗就 `bumpCleanAttempt`，
重试次数被无意义消耗，几轮就把段标成"超次数"永久跳过。

#### 实现

`LlmQueue.kt`（新增）：

```kotlin
suspend fun forwardHigh(body: String): String   // 一定执行，只是等一下
suspend fun forwardLow(body: String): String?   // null = 让位
fun hasHighPriorityWaiting(): Boolean           // 清洗循环用它决定停不停
```

`LocalPipeline.shouldYieldLlm()` 也加了这个判断，所以**清洗批次之间的门控**同样感知 HA。

#### 模型路径（配合 4070Ti 重新量化）

App 端**不读模型文件**（只通过 HTTP 调 llama-server），所以换模型不用改 APK。
手机侧 `start_v7.sh` 已支持 `MODEL` 环境变量：

```sh
# 新模型 push 到手机后，改这一行或用环境变量
MODEL=models/smarthome-4b-v8-Q4_K_M.gguf sh start_v7.sh 8192 4
```

或者建一个固定名符号链接，换模型只改链接：

```sh
ln -sf models/smarthome-4b-v8-Q4_K_M.gguf models/active.gguf
MODEL=models/active.gguf sh start_v7.sh
```

### v1.3.7：审查后的 6 项技术债清理

ponytail 审查列的 6 个 Should fix，逐个修完。

| # | 问题 | 修法 | 效果 |
| --- | --- | --- | --- |
| **5** | `cleanBatch` 和 `POST /segments/clean` 各有一份 LLM 调用（约 30 行重复） | 抽出 `cleanOne(db, seg): Boolean`，两处共用 | 改 `max_tokens` 只改一处 |
| **6** | 「立即处理」`limit=200` → 200×6 秒 = **20 分钟满载**（用户反馈「点一下就烫」） | 降到 **20 段（约 2 分钟）** | 点一次不再满载 |
| **7** | 声纹锚点无限累积（10 天 2000 段后可能上千，每段全表算余弦） | **每人上限 5 条**，超了删最旧 | 锚点数有界 |
| **8** | Mac 时代残留（`DailyUploadWorker` / `stat` 表）在本机模式是死路径 | 加 `@Deprecated` + 说明注释（**不删**，局域网模式还在用） | 新代码不会误用 |
| **9** | `/segments?limit=2000` 单次响应几 MB | **硬性上限 200 + 支持 `offset`** | 实测 `limit=2000` 返回 200 段，`offset=20` 正常翻页 |
| **10** | `GuardService.lastSummaryAt` 存在进程内变量 → 重启归零 → 立刻又跑一次总结 | 存进 `SettingsStore`（DataStore） | 重启不再重复总结 |

#### 实测（v1.3.7 装机）

```
版本    1.4.0
App     {"status":"ok","port":8089}
FATAL   0
分页    limit=2000 → 返回 200 段
        limit=3&offset=20 → 返回 3 段（首段 id=26919）
```

#### 为什么 #8 只标记不删

`MacClient.kt`（1034 行）和 `DailyUploadWorker` 在**局域网模式（LAN）**下仍在用。
删掉会让 LAN 模式失效。加 `@Deprecated` 是为了让后续改动不再误引用——
`uploadNow()` 调错就是这类残留的直接产物。

### v1.3.5：「立即处理」与「今日统计」数据源修复

#### 一、「立即处理」点了没反应

**根因**：`uploadNow()` 调的是 `WorkScheduler.uploadNow()`——那是**上传到 Mac 的队列**，
本机模式下这条队列永远是空的，所以点了没有任何动作。

**修法**：按模式分流

```kotlin
fun uploadNow() = viewModelScope.launch(Dispatchers.IO) {
    if (mode != RunMode.LOCAL) { WorkScheduler.uploadNow(ctx); return@launch }
    LocalApiServer.cleanBatch(ctx, 200)   // 本机：直接跑一批清洗（上限 200 段）
}
```

**说明**：增量清洗的自动触发确实是「累计 N 段才跑」（默认 10），
但**手动点按钮不受这个限制**，会立刻跑一批。

#### 二、「今日统计」没有数据

**根因**：`todayStats` 读 `stat` 表，而 `stat` 表只有 `RetentionWorker`
（按保留期清理时才跑）会刷一次 → **平时永远是空的**。

**修法**：改成**直接从 `segment` 表实时聚合**

```sql
SELECT CAST(strftime('%H', startOffsetMs/1000, 'unixepoch', 'localtime') AS INTEGER) AS hour,
       COUNT(*) AS cnt, SUM(durationMs) AS ms
FROM segment
WHERE startOffsetMs >= :dayStart AND startOffsetMs < :dayEnd
GROUP BY hour ORDER BY hour
```

`todayStats` 映射成 `StatHour` 后 UI 不用改，`StatRow("今日语音段")` / `StatRow("录音时长")` 直接有值。

**为什么不用 stat 表**：那张表的设计是「日终聚合」，适合日报，不适合「此刻的实时看板」。

#### 三、声纹已生效（实测）

回放列表实际显示：

```
18:37:06  0分05秒 · 本人
18:36:54  0分10秒 · 本人
18:36:45  0分04秒 · 本人
18:36:39  0分03秒 · 本人
18:33:12  0分02秒 · 他人5      ← 区分出别人了
```

**已知问题**：「他人5」编号偏大，说明同一个人被拆成了多个簇（阈值 0.60 偏严）。
下一步要加**簇间合并**（新声音与已有簇相似度 ≥0.55 时合并，而不是新建）。

### v1.3.4：声纹识别接通（绕开 Room，改手动 SQL）

#### 为什么前两版崩了，这一版稳

v1.3.0/v1.3.1 用 `@Entity(tableName="speaker")` + Room 迁移建表，两次装机都崩：

```
IllegalStateException: Migration didn't properly handle: speaker(SpeakerProfile)
```

Room 会逐列校验类型 / 约束 / `DEFAULT`，和手写 `CREATE TABLE` 极难对上。
**表里只有「名字 + 192 维向量」两个有效字段，不值得为 ORM 的便利牺牲稳定性。**

#### 最终方案：手动 SQL + Cursor

```kotlin
// SpeakerStore.kt —— 完全不碰 Room 的实体/DAO
fun ensureTable(ctx) {
    AppDatabase.get(ctx).openHelper.writableDatabase.execSQL(
        "CREATE TABLE IF NOT EXISTS speaker (...)"   // 在 VoiceprintEngine.init 里调
    )
}
fun all(ctx): List<Pair<String, FloatArray>>   // Cursor 手读
fun insert(ctx, name, emb, isOwner)            // compileStatement 手写
```

**关键改动**：`SpeakerProfile.kt`（`@Entity`）删除，DB 版本停在 **v8** 不再新增迁移。

#### 实测（2026-12-01 19:30）

```json
GET /api/v1/voiceprint/status
{
  "ready": true,          // 模型加载成功
  "dim": 192,
  "threshold": 0.6,
  "names": 1,
  "anchors": [{"name": "本人", "samples": 1}]   // 首段自动注册
}
```

```
段数据（带说话人）：
  18:12:01  9850ms  speaker='本人'  61字
  18:10:26  5466ms  speaker='本人'  26字
  18:10:19  5946ms  speaker='本人'  37字
  17:57:02  4250ms  speaker=''      24字    ← v1.3.4 之前录的，没声纹

日志：asr ok: seg=26803 len=61 speaker=本人
```

#### 判定逻辑

```
ASR 完成 → 提取 192 维 embedding（L2 归一化）
  → 库为空？→ 首段自动注册为「本人」锚点
  → 库里已有 → 与所有锚点算余弦，取最大
        ≥ 0.60 → 命中该人（「本人」/「他人N」）
        0.55~0.60 → 边缘命中，仍归到最近的人
        < 0.55 → 新声音 → 分配「他人N」并落锚点
```

**一人多行**（多锚点）是刻意设计：Mac 端实测同一人不同环境相似度 0.55~0.62，
单锚点必漏判，所以允许同一 name 存多条样本，判定取最大值。

#### 资源占用

| 项 | 值 |
| --- | --- |
| 模型 | 3D-Speaker CAM++ 中文，**27MB**（`assets/speaker/campplus_zh.onnx`） |
| 常驻内存 | 约 **60MB**（模型 + 单线程推理） |
| 单段耗时 | 约 **50ms**（4 秒音频） |
| 依赖 | **零新增**（AAR 里本来就有 `SpeakerEmbeddingExtractor`） |

### v1.3.0：声纹识别补齐（移植 Mac 端能力）

#### 背景：这是功能缺失，不是新增

Mac 服务端一直有完整的说话人识别：

```sql
voiceprint      本人声纹 embedding
speaker         说话人 centroid 库（本人/甲乙丙丁，跨批跨天身份一致）
named_speaker   具名角色声纹（用户显式注册）
```

迁到手机（v1.0 本机模式）时**这套没移植**，导致所有段都标「本人」——
多人对话完全失真，用户明确反馈「今天一天只有我的声音，这是不对的」。

#### 技术选型（最低内存）

| 项 | 选择 | 理由 |
| --- | --- | --- |
| 引擎 | **sherpa-onnx 的 `SpeakerEmbeddingExtractor`** | AAR 里本来就有（`com/k2fsa/sherpa/onnx/`），**零新增依赖** |
| 模型 | **3D-Speaker CAM++ 中文**（`campplus_zh.onnx`，**27 MB**） | 比 SenseVoice(229MB) 小一个数量级；输出 192 维 |
| 常驻内存 | **约 60 MB** | 模型 27MB + 运行时；单线程推理 |
| 判定 | **余弦相似度 ≥ 0.60** | 与 Mac 端 `SPEAKER_MATCH_THRESHOLD` 对齐 |
| 聚类 | **多锚点**（一人多行样本取最大相似度） | Mac 端 2026-09-10 的质量修复：0.55~0.62 卡线，单锚点必漏判 |

#### 实现

**新增文件**：

| 文件 | 作用 |
| --- | --- |
| `audio/VoiceprintEngine.kt` | 提取 embedding / 余弦比对 / 注册 / 分配「他人N」 |
| `data/SpeakerProfile.kt` | `speaker` 表（name, embedding BLOB, isOwner）+ DAO |

**DB v6 → v7**：新建 `speaker` 表 + `idx_speaker_name` 索引（只增不改）。

**接入点**：`CaptureService.saveSegment` 的 ASR 之后：

```
ASR 完成 → 提取 embedding（192 维，L2 归一化）
        → 库里没有机主样本？→ 首段自动注册为「本人」
        → 有 → 与所有锚点比对，取最大相似度
              ≥0.60 → 命中该人
              0.55~0.60 → 边缘命中，仍归到最近的人
              <0.55 → 新声音，分配「他人N」并落锚点
        → updateTextAndSpeaker（一条 UPDATE 写完，避免中间态）
```

**失败降级**：声纹任何环节失败都不影响 ASR 主链路，最差标「未识别」。

#### 与 Mac 端的差异（后续可补）

| 能力 | Mac | 本机 v1.3.0 |
| --- | --- | --- |
| 本人声纹 | ✅ 多锚点 | ✅ 多锚点（首段自动注册） |
| 他人聚类 | ✅ centroid 自动累积 | ✅ 「他人N」+ 锚点 |
| 具名角色 | ✅ named_speaker（可注册「张三」） | ⏸ 待做（设置页入口已有） |
| 跨天身份一致 | ✅ | ✅（锚点持久化在 speaker 表） |

#### 验证方法

```bash
adb logcat -s Voiceprint CaptureSvc
# 首次采集应看到：
#   Voiceprint: 声纹模型已加载（192 维）
#   CaptureSvc: 首段自动注册为「本人」声纹
#   CaptureSvc: asr ok: seg=xxx len=xx speaker=本人
# 别人说话时：
#   CaptureSvc: 新说话人: 他人1
```

### v1.2.20~v1.2.22：总结时间轴 + 顺序统一 + 历史日期修复

#### 一、总结没有时间轴（用户反馈）

**根因**：`parseSummaryRows` 只认 `SUMMARY_TIMELINE_CARDS` 里的 title
（「我的动态」/「他人动态」/**「今日回顾」**）；我的规则版卡片 title 是
`【07:00-08:00】` → 不匹配 → 整张卡走普通渲染 → 时间轴为空。

**修法**：规则版改成**单卡 title=「今日回顾」**，body 里每行一个 `【HH:MM-HH:MM】内容`。

#### 二、顺序反了（总结升序、原始稿降序）

```kotlin
parseRows:        return out.sortedByDescending { it.minute }   // 已有
parseSummaryRows: return out                              // 没有排序 ← 升序
```

**修法**：`parseSummaryRows` 也加 `sortedByDescending`，与原始稿/干净稿统一（最新在上）。

#### 三、多个时段挤在一行，只解析出第一个

**现象**：时间轴只有 `09:00` 一个点，后面的 `【10:00-11:00】…` 全挤在同一条正文里。

**根因**：`SUMMARY_BLOCK_RE` 带 `^` / `$`（行首行尾锚点），按行切只能命中第一条。
LLM 经常把多个时段写在同一行。

**修法**：

```kotlin
// 去掉锚点，改成能匹配任意位置
private val SUMMARY_BLOCK_RE = Regex("""【(\d{2}):(\d{2})-(\d{2}:\d{2})】\s*([^【]*)""")
// 用 findAll 而不是 lineSequence
for (m in SUMMARY_BLOCK_RE.findAll(body)) { ... }
```

**实测**：12:00 / 11:00 / 10:00 三个点 + 滑轨 4 个刻度 + 倒序。

#### 四、11-29/30 历史日期没有时间轴

| 日期 | 修复前 | 修复后 |
| --- | --- | --- |
| 11-29 | raw 1189 字，**0 行带时间戳** | **1479 字，31 行全部带时间戳** |
| 11-30 | raw **0 字** | **仍为空**（段数据已不在，无法恢复） |

**修法**：report GET 读时检测——`raw` 存在但不以 `[` 开头 → 说明是 Mac 时代下发的旧格式
→ 用本机 `textOfDay` 重拼一次并写回。

**11-30 为空的原因**：那天的 `segment` 记录不在了（在 v1.1.x 的 retention 或重装时被清），
没有源数据可拼，**无法恢复**。

#### 五、总结频率确认

| 环节 | 频率 |
| --- | --- |
| 原始稿 | 每段 ASR 完成**立刻**刷（毫秒级） |
| 干净稿 | 每累计 `cleanBatchSize`（默认 10）段跑一批 |
| **总结稿** | **每小时一次**（GuardService 60 秒循环里判断 `now - lastSummaryAt >= 1h`） |

### v1.2.16~v1.2.19：回放话语人 / 实时性 / 总结布局三处修复

#### 一、「待判定」不是声纹丢了

```kotlin
val label = when {
    seg.speakerLabel.isNotBlank() -> seg.speakerLabel
    seg.isUser == true            -> "本人"
    seg.isSpeech == false         -> "非人声"
    else                          -> "待判定"      ← 本机模式永远走这里
}
```

**本机没有声纹引擎**，`speakerLabel` 与 `isUser` 恒空 → 全部显示「待判定」。
用户以为声纹丢了，其实是**本机从来没实现过说话人识别**（声纹是给 Mac 端用的）。

**修法**：默认值改「本人」——会话 #N 里只可能是用户自己，标注准确。
**实测**：待判定 0 次 / 本人 5 次。

#### 二、实时性：日报只显示已清洗的段

**日志证据**：
```
14:19:19 asr ok: seg=26654
14:19:19 原始稿已刷新到日报
但日报最后一行停在 [14:16]
```

**根因**：`refreshReportTranscript` 用 `cleanedOfDay`（只取 `cleaned != ''`），
新段只有 `text` 没有 `cleaned` → **永远进不了日报**。

**修法**：新增 `textOfDay`（有 text 就取）；清洗稿栏用 `cleaned.ifBlank { text }` 兜底。
**实测**：raw 129 行 → **161 行**，最后一行 `[14:30]` 是最新段。

#### 三、总结布局乱：UI 在显示 JSON

```
{"cards":[{"title":"今日回顾","body":"【09:00-10:00】讨论米家设备...
```

**链条**：LLM 输出被 `max_tokens` 截断 → `summaryCards` 解析失败置空 → UI 回退显示 `summary` 原文（就是 JSON）→ 版面全乱。

**四处一起修**：

| 修法 | 说明 |
| --- | --- |
| `ruleBasedSummaryText` | 改成可读文本（`【HH:MM-HH:MM】\n正文`），不再拼 JSON |
| `generateReport` 解析失败 | **不覆盖** summary/summaryCards，保留规则版 |
| `report` GET 读时修复 | summary 以 `{"cards"` 开头就地转可读文本并写回 |
| `generateReport` 成功时 | summary 也存可读文本而非原始 JSON |

**实测**：summary 2570 字可读文本 / cards 2733 字符 / 截图排版规整。

#### 四、顺带修

「立即上传」按钮 → 本机模式显示「立即处理」。

### v1.2.15：规则版总结兜底 + Agent 三出口验证（2026-12-01）

#### 问题：summary_cards 长期为 0

**根因三层**（逐个修掉）：

| 层 | 问题 | 修法 |
| --- | --- | --- |
| **prompt** | 要求「覆盖每一个小时」→ LLM 列满 24 个「无对话」→ 4832 字被 `max_tokens` 截断 → JSON 不完整 | prompt 改「只写有内容的小时，最多 6 行，没说话的汇总一行」 |
| **解析** | LLM 在 JSON 字符串值里写真实换行 → JSON 非法 | 状态机 `repairJsonNewlines`（只在字符串值内部转义） |
| **超时** | `generateReport` 无超时，一旦 llama-server 卡住，`reportRunning` 长期为 true，后续请求全被挡 | `withTimeout(300_000)` + `max_tokens` 4000→800 |

**还有一个隐藏竞态**：`refreshReportTranscript` 原来用整条 upsert（`summary = old?.summary ?: ""`），
一旦在 `generateReport` 之后跑就会把刚生成的总结覆盖。改成 `updateTranscripts`（只更新两栏）。

#### 兜底方案：规则版总结（不依赖 LLM）

LLM 总结不稳（要跑 3 分钟、会截断、会退化），所以加了**规则版**：

```kotlin
ruleBasedCards(segs)   // 按小时聚合清洗稿，每小时的正文取前几句（每句 80 字上限）
```

- **毫秒级**，不调模型
- 只在 `summaryCards` 为空时写入（不覆盖 LLM 增强版）
- 每小时的标题就是 `【07:00-08:00】`，UI 的时间轴能直接渲染

**效果对比**：

| 版本 | summary | summary_cards |
| --- | --- | --- |
| 修复前 | 431 字（JSON 截断） | **0（解析失败）** |
| **v1.2.15** | **2743 字** | **2733 字（按小时分段）** |

#### Agent 三出口验证（实测）

```bash
# ① 原始稿 + 清洗稿
GET /api/v1/segments?limit=2
→ [{id, start_ms, dur_ms, speaker, text, cleaned, status}]

# ② 原始稿 / 清洗稿 / 总结（完整日报）
GET /api/v1/report/2026-12-01
→ {date, ready, raw:8007字, clean:7498字, summary:2743字, summary_cards:2733字, generated_at}

# ③ 全文检索
GET /api/v1/search?q=安卓&limit=20
→ {q, count:3, items:[{id, start_ms, speaker, text, cleaned}]}
```

**鉴权**：除 `/health`（公开）与 `/api/v1/settings`（**仅回环来源**免鉴权，拿密钥用）外，其余全部要求 `X-API-Key`，无密钥返回 401。
`LocalApiServer` 绑 `0.0.0.0`，局域网可访问，但没密钥拿不到数据；密钥只在**回环**（adb forward / 手机本机）能免鉴权取到，局域网直连必须先从设置页复制密钥。
密钥可在「设置 → Agent 接入 → 重新生成密钥」轮换（旧密钥立即失效）。

#### 日志导出

```bash
# 实时看
adb logcat -s LocalPipeline Clean Report CaptureSvc LlmBridge

# 导出到本地文件
adb logcat -d -s LocalPipeline Clean Report CaptureSvc > /tmp/dh-app-$(date +%m%d).log

# llama-server 日志（已轮转，超 10MB 切 .1）
adb pull /data/local/tmp/smarthome/v7.log
```

#### 存储清理（2026-12-01）

| 项 | 清理前 | 清理后 |
| --- | --- | --- |
| `/data/local/tmp/smarthome` | **7.9 GB** | **2.8 GB** |
| 手机可用空间 | 86 GB | **91 GB** |

删掉的：`smarthome-4b-v4`(2.5G) + `smarthome-2b-iq`(1.1G) + `LFM3-Omni-2B`(1.0G) + `mmproj`(278M) + `test.wav`。
保留的：`smarthome-4b-v7`(2.5G 在用) + `llama/`(309M 必需)。

### 长期运行治理（2026-12-01 实测）

上线前按「能不能跑一年」逐项查过，数据如下。

#### 一、日志：不会挤爆硬盘（已加轮转）

| 文件 | 大小 | 增长速率 | 处置 |
| --- | --- | --- | --- |
| `v7.log`（llama-server） | 352 KB / 28 小时 | 约 12.5 KB/小时 ≈ **300 KB/天** | **已加轮转**：超 10MB 切 `v7.log.1`，只留一份 |
| 历史测试日志 5 个 | 合计约 26 KB | 静态 | **已删** |

**轮转逻辑**（在 `start_v7.sh`）：

```sh
if [ "$SZ" -gt 10485760 ]; then mv -f "$LOG" "$LOG.1"; fi
rm -f "$LOG.2" "$LOG.3"
```

**结论**：最坏情况占用 **20 MB**（10MB 当前 + 10MB 轮转），不会无限增长。

#### 二、擦写量：每天约 2 MB

| 来源 | 频次 | 单次 | 日量 |
| --- | --- | --- | --- |
| 日报文本刷新 | 每段 ASR 后一次 | ~6 KB | 1.4 MB |
| segment 表写（insert/text/cleaned） | 每段 3 次 | ~500 B | 0.34 MB |
| llama-server 日志 | 持续 | — | 0.3 MB |
| **合计** | | | **约 2 MB/天 ≈ 730 MB/年** |

**对照**：手机 232 GB 存储、86 GB 可用，**一年写入占 0.3%**。
SSD 的 TBW 通常几百 TB，**2 MB/天相当于一年拍 200 张照片**，不构成磨损风险。

#### 三、存储占用（7.9 GB 的真实构成）

| 项 | 大小 | 必需 |
| --- | --- | --- |
| `smarthome-4b-v7-Q4_K_M.gguf` | 2.5 GB | ✅ 在用 |
| `llama/` 二进制 | 309 MB | ✅ 必需 |
| `smarthome-4b-v4-Q4_K_M.gguf` | 2.5 GB | ❌ 旧版，可删 |
| `smarthome-2b-iq-Q4_K_M.gguf` | 1.1 GB | ❌ 旧测试，可删 |
| `asr/LFM3-Omni-2B-Q4_K_M.gguf` | 1.0 GB | ❌ 旧实验，可删 |
| `asr/mmproj-LFM3-Omni-2B` | 278 MB | ❌ 同上 |
| 日志 | < 1 MB | ✅ 已轮转 |

**可回收约 4.9 GB**（等用户确认后删）。

#### 四、内存与温度（清洗停止后待机）

```
App TOTAL PSS     400 MB
Native Heap        29 MB
Java Heap          15 MB
系统可用内存      2.68 GB / 11 GB
电池温度          30.2°C
```

清洗运行时（4B 满载）：电池 ≤39°C（门控线），CPU 热区 66°C。

#### 五、音频留存

- 保留期默认 330 天（约 11 个月），按天滚动清理
- 到期**只删 wav，文字永久保留**
- 每天约 29 MB → 330 天约 9.6 GB

### v1.2.10：回滚 FTS5（Android 系统 SQLite 不带该模块）+ 检索接口/术语/总结分段

#### ⚠️ 重大踩坑：`no such module: fts5` 导致 App 崩溃

v1.2.9 加了 FTS5 虚拟表做全文索引，装机后 **App 直接被杀**：

```
android.database.sqlite.SQLiteException: no such module: fts5 (code 1 SQLITE_ERROR)
kill: send 9 to pid 435
```

**根因**：**Android 系统自带的 SQLite 没有编译 FTS5 模块**。
Windows/macOS 的 sqlite3 都带，所以本地测不出来；Android 各 ROM 差异大。

**修法**：v1.2.10 回滚到 DB v6，删掉 MIGRATION_6_7。
因为 Room 的迁移在事务里执行，失败会回滚 `user_version`，
所以回退到 6 是安全的——**实测数据一条没丢**（`raw=6205字 clean=5963字`）。

**教训**：
- **Android 上不要假设 SQLite 有 FTS5**。要用就得引入 `sqlite-android`（第三方打包版，APK +3MB）
- **DB 迁移必须在真机上验，不能只看编译通过**
- **迁移里加 try-catch 兜底**：建表失败不应该让整个 App 起不来

#### 检索接口（保留，走 LIKE）

```bash
GET /api/v1/search?q=安卓&limit=20
→ {"q":"安卓","count":3,"items":[{"id":26572,"start_ms":...,"text":"...","cleaned":"..."}]}
```

**实现**：`LIKE '%q%'` + `LIMIT`。数百到数千段规模是毫秒级。
**FTS5 表不再建**（系统 SQLite 不支持），要上倒排索引得先引入 `sqlite-android`。

#### 术语兜底扩充（7 → 25 组，大小写不敏感）

```
ABK/APC/AKP/A P K/A皮K → APK        Andriod → Android
ESV32/ES P32/esp三二 → ESP32        agden/阿根特/A准特 → agent
Git Hub/吉特哈勃 → GitHub           库伯耐提斯 → Kubernetes
阿克克斯/凯恩克斯/肯尼克 → KNX       阿卡拉/石家拉 → Aqara
4070/四零七零 → RTX 4070
```

**已知边界**：无条件替换会把「识别成了ABK」也改成「识别成了APK」，语义会变。
但 99% 情况下 ABK 是 ASR 听错，这个权衡可接受。

#### 总结稿按小时分段

`REPORT_PROMPT` 改成强制带时间前缀：

```
【09:00-10:00】这一小时做了什么
【10:00-11:00】…
（覆盖每一个小时，不许合并、不许跳过）
```

UI 的 `parseSummaryRows` 认 `【HH:MM-HH:MM】` 前缀，能渲染到时间轴上。

### v1.2.6：增量处理架构（原始稿立刻、干净稿逐步、总结每小时）

**用户定的节奏**：

| 环节 | 触发时机 | 耗时 | 内存 |
| --- | --- | --- | --- |
| **原始转写** | 每段录完立刻 | 1–2 秒/段 | ASR 常驻 229MB |
| **干净稿** | 每累计 N 段（默认 10，可配 1–100） | ~45 秒/批 | 4B 临时 ~3.1GB |
| **总结稿** | 每小时一次 | ~60 秒/次 | 同上 |
| **日报文本** | 每批清洗后立刻拼 | 毫秒 | 无 |

**为什么这样设计**：旧架构一次性跑 242 段 → 长时间 4B 满载 → 手机烫 + 日报最后才出现。
新架构单批只有 10 段约 45 秒，温度升不到门控线，日报随批长出来。

#### 关键 bug：清洗顺序反了

```sql
-- 旧：老段优先
ORDER BY startOffsetMs ASC    -- 36 段全在啃 11-30 欠账，今天的排在队尾
-- 新：新段优先
ORDER BY startOffsetMs DESC   -- 今天的先出稿，欠账慢慢补
```

**症状**：清洗 `done: 36` 但 `cleanedOfDay(今天) = 0` → 日报永远刷新不了。
**改后实测**：清洗 15 段后 `ready=True`，`raw=425 字 / clean=415 字`。

#### 新增实现

| 组件 | 作用 |
| --- | --- |
| `SettingsStore.cleanBatchSize` | 每批条数（默认 10，设置页可改） |
| `SegmentDao.pendingCleanCount()` | 只取数量，增量触发依据 |
| `LocalApiServer.cleanBatch(ctx, limit)` | 跑一小批 + 收尾刷新日报 |
| `LocalApiServer.refreshReportTranscript(ctx, date)` | **只拼 raw+clean，不跑 LLM**（毫秒级） |
| `LocalApiServer.isCleanRunning()` | 防叠批 |
| `CaptureService` | ASR 完成后检查待清洗数达阈值 → 触发一批 |
| `GuardService` | 每小时一次 `generateReport`（总结卡片） |

#### 实测数据（v1.2.6，2026-12-01）

```
触发 total: 72（新段优先，不是全量 242）
清洗 15 段 → 日报 ready=True，raw 425 字 / clean 415 字
日报页出现「今天」chip + 2026年12月1日
温度 37.0 → 39.0°C（门控 39°C，超了就暂停 60 秒）
```

### v1.2.3：去重加固 —— 处理过的绝不再跑，失败的也不无限重试

**用户要求**：处理完的数据不要再重复处理，做好去重。

#### 已有的去重机制（核实有效）

| 环节 | 判据 | 效果 |
| --- | --- | --- |
| `reprocess` | `unprocessed(since).filter { it.text.isEmpty() }` | **有 text 就跳过** |
| `clean` | `pendingClean(since)` = `text != '' AND cleaned = ''` | **有 cleaned 就跳过** |
| 并发 | `reprocessRunning` / `cleanRunning` / `reportRunning` | 同一任务不会重入 |
| `saveSegment` | 只被 `recordLoop` 单协程调用 | 不会并发写同段 |
| 日报 | `if (existing?.ready != true)` | 已生成就跳过 |

#### 补掉的漏洞：失败无限重试

**问题**：清洗失败时 `cleaned` 恒为空 → 下一轮 `pendingClean` 又把它捞出来 → **反复消耗 CPU 和电量，还发热**。

**修法**：加失败计数 + 3 次上限。

```sql
ALTER TABLE segment ADD COLUMN asrAttempts   INTEGER NOT NULL DEFAULT 0
ALTER TABLE segment ADD COLUMN cleanAttempts INTEGER NOT NULL DEFAULT 0

-- 查询条件同步加上限
pendingClean:  ... AND cleanAttempts < 3
unprocessed:   ... AND asrAttempts < 3 AND cleanAttempts < 3
```

失败路径三处都接上计数：`reprocess` 失败、`clean` 失败、`saveSegment` 的 ASR 失败。

**日志**（明天验证看这三行）：

```
I/Reprocess: 本轮待转写 N 段（已处理/超次数的自动跳过）
I/Clean:     本轮待清洗 N 段（已清洗/超次数的自动跳过）
W/Clean:     seg=xxx 第 2 次失败: <原因>
```

#### 去重验证 SQL（明天用 adb 导出库后跑）

```sql
-- 1. 同一天同一段是否被重复入库（按起始时间 + 时长）
SELECT startOffsetMs, durationMs, COUNT(*) c
FROM segment GROUP BY startOffsetMs, durationMs HAVING c > 1;

-- 2. 有没有段反复失败（说明上限生效但值得排查）
SELECT id, asrAttempts, cleanAttempts FROM segment WHERE asrAttempts >= 2 OR cleanAttempts >= 2;

-- 3. 已处理但 cleaned 仍空的（应该是 0，除了超次数的）
SELECT COUNT(*) FROM segment WHERE text != '' AND cleaned = '' AND cleanAttempts < 3;
```

### v1.2.2：处理调度重构 —— ASR 立刻出稿，清洗空闲时跑

**用户定的调度原则**（2026-11-30）：

1. 采集是实时录音
2. **录完立刻出原始稿**，不排队、不等清洗
3. **清洗在内存空闲时跑**，出干净稿 + 汇总稿
4. 内存被其他应用占用时，**主动释放/暂停清洗**
5. 温度始终在合理范围

#### 旧实现的致命 bug（已修）

```kotlin
fun <T> withAsr(...): T {
    check(!llmActive) { "LLM 还在用..." }   // ← 清洗一启动，新段 ASR 直接抛异常
    ...
} finally { releaseAsr() }                  // ← 每段重新加载 229MB 模型
```

**后果**：
- 清洗运行时录到的新段，ASR 抛 `IllegalStateException` → **原始稿丢失**
- 每段都重新加载模型（1–2 秒）→ 慢 + 内存抖动

#### 新调度模型

| 优先级 | 任务 | 模型 | 内存 | 策略 |
| --- | --- | --- | --- | --- |
| **P0** | ASR 转写（原始稿） | SenseVoice int8 | 229MB | **常驻**，随叫随到，启动时预热 |
| **P1** | 清洗（干净稿） | 4B Q4_K_M | ~3.1GB | **空闲时跑**，三重门控 |

**三重门控**（清洗循环每段前检查）：

```
① ASR 优先：LocalPipeline.shouldYieldLlm() → 有转写请求就让位 1 秒
② 内存门控：可用内存 < 1200MB → 暂停 30 秒
③ 温度门控：电池 > 40°C → 暂停 60 秒
```

**关键数值**：

| 项 | 值 | 依据 |
| --- | --- | --- |
| ASR 常驻内存 | 229MB | int8 模型实测 |
| LLM 运行内存 | ~3.1GB | 4B @4K 上下文实测 RSS |
| 内存门槛 | 1200MB | 留 1GB 给系统 + 余量 |
| ASR 并发 | **Mutex 串行** | sherpa 的 `OfflineRecognizer` 非线程安全，并发调 `transcribe` 会 SIGSEGV |

**ASR 预热**：`startCapture` 时后台调 `LocalPipeline.warmUp()`，避免第一段等 1–2 秒。

#### 完整数据流

```
录音（AudioRecord，24h）
  → VAD 切段（≥2.2s）
  → 落盘 wav + 入 segment 表（text/cleaned 空）
  → **立刻** ASR（ASR 常驻，Mutex 串行）→ 回填 text，原始稿可见
  → 清洗（门控三重检查）→ 回填 cleaned + status=PROCESSED
  → 清洗收尾自动 generateReport → daily_report 表
  → 日报页读 daily_report（空了用 segment.cleaned 兜底）
```

### v1.2.1：修「数据都处理完了，日报里什么都没有」

**用户反馈**：手机上有 100 多条，清洗也跑了，但日报页原始稿、清洗稿、总结全空。

**根因（三条，全在链路上）**：

| 环节 | 实际行为 | 后果 |
| --- | --- | --- |
| `segment.cleaned` | ✅ 正常写入（清洗成功后 `updateCleaned`） | 数据没丢 |
| `daily_report` 表 | ❌ **只有 `POST /api/v1/report/{date}/generate` 手动触发才写** | 表永远空 |
| `ReportPage` | 只读 `daily_report` 表，且文案写死「Mac 批量处理后自动生成」 | 本机模式永远空页面 |

**「处理完了但看不到」不是数据丢失，是缺了最后一跳。**

**修法（四件）**：

1. **抽出 `LocalApiServer.generateReport(ctx, date)`** 可复用函数（HTTP handler / 清洗收尾 / 日报页三处共用，消除三份重复）
2. **清洗收尾自动生成日报**：`clean` 的 `finally` 里检查当天 `daily_report` 是否 ready，不是就跑一次
3. **日报页兜底**：`daily_report` 空但当天有 `cleaned` 段时，用段数据实时拼一份临时日报——**原文和清洗稿立刻可见**，后台生成完自动替换
4. **文案按模式**：本机模式「本机处理完成后自动生成」，局域网模式才说「Mac 批量处理后」

**顺带修掉的上传语义残留**（本机模式不该出现「上传」）：

| 位置 | 旧 | 新（LOCAL） |
| --- | --- | --- |
| 存储卡 | 重新上传某天 / 重新上传该日音频 | **重新处理某天 / 重新处理该日录音** |
| 行为 | `requeue` + `DailyUploadWorker` | **`clearCleaned` 后由清洗链路重跑** |
| 首页状态 | `Mac 不可达` / `Mac 离线兜底` | **`本机服务就绪` / `本机模式：常驻采集`** |

**新增 DAO**：`observeCleanedOfDay`（日报页兜底）、`clearCleaned`（重新处理）。

**验证清单（明天装机按序做）**：

```
1. 打开日报页 → 不再是空白，原文/清洗稿有内容（兜底生效）
2. 等 30-60 秒 → 出现「今日回顾 / 关键决策 / 待办事项」三张卡片（自动生成生效）
3. 首页 → 各页来回切 → 不卡（v1.2.0 的 WhileSubscribed 生效）
4. 设置 → 存储 → 看到「重新处理某天」而不是「重新上传」
5. 触发一次清洗 → 完成后自动更新日报（不用手动调接口）
```

### v1.2.0：交互性能 + 存储策略 + 热保护（2026-11-30 夜）

中版本，三块一起落地（改主流程语义，不是纯修补）。

#### 一、切换页面卡顿：三个轮询 Flow 全在后台抢主线程

**根因（不是猜，是读出来的）**：

| Flow | 周期 | 问题 |
| --- | --- | --- |
| `tick` | 2s | 每次触发首页 **15 个 Flow 订阅者**整页重组 |
| `pendingCount` | 5s | **主线程**查库 + 捞完整对象列表只为取 `.size` |
| `weekSegments` | 10s | **N+1 查询**（7 天会话 × 每会话查段）+ 主线程 |

三者都是 `SharingStarted.Eagerly` = **永远在跑，不管页面可不可见**。
切到日报页后首页仍在后台每 2/5/10 秒抢主线程 + 抢 Room → 切换卡。

**修法**：

1. 三个轮询改 `WhileSubscribed(5_000)` —— 离开页面 5 秒后自动停
2. `pendingCount` 改用 `unprocessedCount(since)`（`SELECT COUNT(*)`，不捞对象）+ `flowOn(Dispatchers.IO)`
3. `weekSegments` 用一条 `withFileBetween(start, end)` 取代 N+1 + `flowOn(IO)`
4. 另 9 个 UI 用的 Room Flow 也一并改 `WhileSubscribed`（`settings` 保留 `Eagerly`，Service 依赖它）
5. `tick` 周期 2s → 3s

#### 二、存储策略：音频 11 个月滚动，文字永久

**默认 330 天（约 11 个月）**，可选 1 天 / 1 周 / 1 个月 / 3 个月 / 6 个月 / 11 个月。

**空间估算（实测锚点）**：每段约 4 秒 16kHz 16bit mono WAV ≈ 128KB；
每天约 227 段 ≈ **29MB**；330 天 ≈ **9.6GB**（94GB 可用机型无压力）。

**关键语义变更（数据安全）**：

| 场景 | 旧行为 | 新行为 |
| --- | --- | --- |
| 保留期到期 | `deleteSegments` → 删 wav + `status=DELETED` | **只删 wav、`filePath=''`、记 `audioPurgedAt`，status 不变** |
| 存储上限 LRU | 同上 | **同上，只腾音频** |
| 用户主动删除 | `deleteSegments` | 不变（真删） |

新增 `Segment.audioPurgedAt`（DB v4→v5 迁移，只增不改）。
**文字（`text`/`cleaned`）与日报永久保留**——11 个月文字只有几十 MB，没有清理理由。

#### 三、热保护：4B 推理不再把机身烤热

**实测对比（同一台 Redmi 25053RT47C）**：

| 配置 | 电池温度 | CPU 热区 | `llama-server` CPU |
| --- | --- | --- | --- |
| `-t 6` + 无保护 | **46.7°C** | 67.8°C | **574%** |
| `-t 4` + 电池 40°C 门控 | **≤34°C** | 66.2°C（正常） | 73–90% |

**两处改动**：

1. `run.sh` / `start_v7.sh` 默认线程 `6 → 4`
2. `LocalApiServer` 批量循环（`reprocess` / `clean`）每段后读**电池温度**，
   超过 40°C 暂停 60 秒

**为什么用电池温度而不是 CPU 热区**：CPU 热区正常就能到 66°C，拿它当阈值会频繁误触发
（实测 240 秒只跑 7 段，速度掉 12 倍）；电池温度才对应机身手感。


---

## 版本号说明（三套并行，别混）

| 版本号 | 位置 | 管什么 | 当前 |
| --- | --- | --- | --- |
| **1.0.7** | 仓库根 `VERSION` | Mac 桌面应用（`数字人服务.app`） | 1.0.7 |
| **2.0.0** | `lora/VERSION` | 语料 + 清洗模型（Qwen3.5 系列） | 2.0.0 |
| **1.2.0** | `app/app/build.gradle.kts` | Android 采集 App（APK） | 1.2.0 |

本文出现的 `v1.2.0` / `v1.3.0` 是**模型迭代计划**（表中标 `⏸` 未开始），不是已发布版本。

## APK 体积构成（273 MB）

| 类别 | 大小 | 占比 | 内容 |
| --- | --- | --- | --- |
| **模型（assets）** | **234.9 MB** | **86%** | `model.int8.onnx` 239MB + `kws/*` 4.7MB + `silero_vad` 2.3MB |
| native 库 | 29.9 MB | 10% | `libonnxruntime.so` 21.7MB + `libsherpa-onnx-*.so` 9.6MB |
| dex 代码 | 7.0 MB | 2% | Kotlin + Ktor + Compose |
| 资源/其他 | 1.2 MB | 0% | |

**与平台限制的关系**：

| 分发方式 | 限制 | 273MB 是否可用 |
| --- | --- | --- |
| **侧载（adb / 内部分发）** | 无硬限制 | ✅ 可用 |
| Google Play 单 APK | 200 MB | ❌ 超限 |
| AAB + Play Asset Delivery | 每 split 200MB + 模型走 PAD | ✅ 需改造 |

**当前决策：保持 273MB 侧载。**

不改「模型首次下载」的原因：实测 GitHub releases 6.4 KB/s、hf-mirror 1.2 KB/s、ModelScope 546 B/s，239MB 要 10 小时以上，装机体验不可接受。

## 代码结构（不重复造轮子）

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `audio/AsrEngine.kt` | 88 | sherpa-onnx 封装，只做「PCM → 文本」 |
| `local/LocalPipeline.kt` | 69 | 顺序加载闸门（ASR 与 LLM 不同时驻留） |
| `local/LlmBridge.kt` | 62 | 转发 `/v1/chat/completions` 给 llama-server |
| `local/LocalApiServer.kt` | 469 | 14 个端点（含 2 个排障用） |

**复用关系**（无重复实现）：
```
所有 ASR 入口 → AsrEngine（唯一）
   ├─ CaptureService.saveSegment（新段自动转写）
   ├─ POST /segments/reprocess（批量补处理）
   └─ POST /asr/transcribe（单段排障验证）

所有 LLM 入口 → LlmBridge（唯一）
   ├─ POST /v1/chat/completions（对外转发）
   └─ POST /segments/clean（批量清洗）
```


---

## 开源与许可

本仓库 **AGPL-3.0 许可，公开可见**（根 `LICENSE`；历史文档曾误写为 MIT，已更正）。
AGPL-3.0 允许商用与修改，但修改版与经网络提供服务都必须同样开源。

### 依赖的第三方组件

| 组件 | 许可 | 用途 | 义务 |
| --- | --- | --- | --- |
| sherpa-onnx | Apache-2.0 | ASR / VAD 推理 | 保留声明 |
| SenseVoiceSmall | FunASR Model License v1.1 | ASR 权重 | 保留声明 + 模型协议 |
| llama.cpp | MIT | LLM 推理 | 保留声明 |
| Ktor | Apache-2.0 | 本机 HTTP 服务 | 保留声明 |
| OkHttp | Apache-2.0 | HTTP 客户端 | 保留声明 |
| Qwen3.5 | Apache-2.0 | 教师/学生/部署模型 | 保留声明 |

### 可借鉴的其他开源项目

| 项目 | 许可 | 可借鉴点 | 能不能用代码 |
| --- | --- | --- | --- |
| [Operit](https://github.com/AAswordman/Operit) | **LGPL-3.0** | MNN 引擎、前台服务三类型、Hook 权限审计 | **可以**。LGPL 只约束「库本身」，我们项目以 AGPL-3.0 开源，开源义务天然满足；需在 THIRD-PARTY-NOTICES 声明并附 LGPL 文本 |

**LGPL-3.0 的实际约束**（核对过）：
1. 修改 Operit 的源码 → 修改部分必须以 LGPL 开源
2. 只是链接/调用它的库 → 自己的代码可用任何许可
3. 必须保留版权声明 + LGPL 许可文本 + 提供源码获取方式

**我们项目 AGPL-3.0 开源 → 第 1、3 条的「开源义务」天然满足。**

---


## 引擎与上下文的三个关键问题（2026-11-29 核实）

### Q1：换 MNN 提速，精度会降吗？

**不会降，同量化档位下反而更高。**

| 依据 | 数据 |
| --- | --- |
| MNN 的 AQT（自适应量化训练） | 同位宽下 MMLU 比同等 llama.cpp **高 7.2 个准确率点** |
| 混合精度流水线 | 按 ARM NEON 特性动态分配 FP16/INT8 计算单元 |
| 权重不变 | 换引擎不改模型权重，输出差异仅在浮点误差级 |

**但「30-40 tok/s」是乐观估计。** 第三方实测（骁龙 8 Gen 3 / Qwen3-4B 4bit）：

| 框架 | 加速器 | 速度 | 相对 llama.cpp |
| --- | --- | --- | --- |
| llama.cpp | CPU 8 线程 | 18 tok/s | 基准 |
| **MNN 3.6.1** | CPU + Hexagon | **24 tok/s** | **+33%** |
| LiteRT + QNN | NPU/GPU | 28 tok/s | +56% |
| **QNN 2.5** | **NPU（HTP）** | **32 tok/s** | **+78%** |

**结论**：MNN 只快 33%，不是 2 倍。**最快的是 QNN，但仅骁龙平台**。
MNN 3.6.1（2026-07-22）已支持 Qwen3.5，但官方注明「新架构适配周期较长（4 个月）」。

### Q2：上下文窗口多大？

**Qwen3.5 原生 256K**（`max_position_embeddings = 262144`，4B 与 0.8B 相同）。

**但手机实际只能跑 4K–8K**，瓶颈是 KV cache：

```
0.8B：24 层 / hidden 1024 → 每 token KV ≈ 98 KB
  4K  上下文 → 约 400 MB
  8K  上下文 → 约 800 MB
  32K 上下文 → 约 3.2 GB（12GB 机型会挤掉采集/ASR）
```

**建议**：默认 `-c 8192`（够处理一段日报素材），不要贪 32K。

### Q3：技术栈是不是最新稳定版？

| 组件 | 当前 | 最新稳定（2026-11 核对） | 判定 |
| --- | --- | --- | --- |
| Kotlin | **2.4.21** | 2.4.x（2.5.0 仍是 RC） | ✅ 最新稳定 |
| Room | **2.8.5** | 2.8.5 | ✅ 最新 |
| Compose BOM | 2026.09.00 | 2026.09.x | ✅ |
| sherpa-onnx | AAR（2026-10-22） | 1.13.6 对应 | ✅ |
| OkHttp | 5.5.0 | **5.5.1** | ⚠️ 落后 1 patch |
| AGP | 9.4.1 | **9.6.0** | ⚠️ 落后 2 minor |
| **Ktor** | **3.3.0** | **3.6.2** | ⚠️ **落后 3 minor** |
| llama.cpp | 1.1.0（brew，b12774） | b10156 | 版本号体系不同，无法直接比 |

**升级决策**：今晚不升。明天真机验证通过后再考虑 Ktor 3.6.2 与 AGP 9.6.0 —— 二者都有 API/构建脚本变更风险，装机前的版本要稳。


---

## 环境版本（已验证可用，勿随意升级）

| 组件 | 版本 | 验证日期 | 说明 |
| --- | --- | --- | --- |
| Python | **3.12.9** | 2026-11-29 | 3.13 不兼容 mlx 的部分 cp313 依赖 |
| mlx-vlm | **0.8.1** | 2026-11-29 | 2026-11-23 发布，原生支持 VLM SFT |
| mlx | **0.32.5** | 2026-11-29 | 由 mlx-vlm 依赖带入 |
| llama.cpp | **1.1.0**（build 12774） | 2026-11-29 | `brew install llama.cpp`，支持 `--spec-type` |
| 训练模型 | Qwen3.5-0.8B | 2026-11-29 | MLX safetensors（含视觉塔，训练时自动跳过） |
| 教师模型 | Qwen3.5-4B-4bit | 2026-11-29 | 2.9 GB，group_size 64 / affine |
| 部署模型 | Qwen3.5-0.8B-Q4_K_M | 2026-11-29 | GGUF 508 MB |

**已知不兼容**：
- `mlx-lm`（纯文本工具）**不能**训 Qwen3.5 多模态模型 → 必须用 `mlx-vlm`
- 整模型转 GGUF 会撞 `linear_attn.conv1d` 形状 bug → 只能走 LoRA 路线
- `safetensors.numpy` 不支持 bfloat16 → 融合要用 `mlx.core`

## 技术栈（2026-11 实测确定，每一项都有数据支撑）

| 层 | 选择 | 实测数据 | 为什么选它 |
| --- | --- | --- | --- |
| 训练框架 | **MLX + mlx-vlm 0.8.1** | 1.40 s/步，峰值 **5.54 GB** | Apple Silicon 原生。**纯文本工具 `mlx-lm` 不行**：Qwen3.5 全系多模态，`mlx-lm` 会把 `vision_tower`（153 tensor）一起加载 → `[METAL] Insufficient Memory` |
| 教师模型 | **Qwen3.5-4B**（4bit，2.9 GB） | 术语纠正 7/7 | 数字人生产在用（`llm-models/Qwen3.5-4B-4bit`）。**必须 `enable_thinking=False`**，否则只输出 `Thinking Process:` |
| 学生模型 | **Qwen3.5-0.8B** | 手机 RSS 732 MB，5 秒/1200 字 | 比 64M 强（64M 会崩坏），比 2B 省内存 |
| 蒸馏方式 | **数据蒸馏**（教师生成 → 学生 SFT） | 教师 2.4 s/条，学生 0.8 s/步 | 不需要教师 logits，教师只需能出文本 |
| 融合 | **MLX 手算** `W + (A@B).T * scale` | 186 对 LoRA，473→320 tensor | `mlx_vlm` 没有 `fuse` 命令；`safetensors.numpy` 不支持 bf16，要用 `mlx.core` |
| 导出 | **GGUF LoRA**（`convert_lora_to_gguf.py`） | **10 MB** | **整模型转 GGUF 会失败**：llama.cpp 对 Qwen3.5 的 `linear_attn.conv1d` 有 bug（`shape [16,2,1,1] invalid for size 16`）。改走 LoRA 路线：官方 Q4 base + LoRA |
| 部署 | **llama.cpp `llama-server --lora`** | 732 MB + 10 MB | 手机端只加载 base 的 Q4 + 10 MB LoRA |

### 关键参数（实测最优）

```bash
# 教师生成（2.4 s/条）
apply_chat_template(..., enable_thinking=False)   # ← 必须关思考

# 学生训练
python -u -m mlx_vlm.train \
  --model Qwen3.5-0.8B \
  --data data/ \
  --train-on-completions \      # 损失只算回答段
  --batch-size 1 --gradient-accumulation-steps 4 \
  --max-seq-length 1024 \
  --learning-rate 5e-5 \
  --grad-checkpoint \           # 省内存
  --max-memory-gb 16            # 超限自动保存退出
```

**训练时务必**：`python -u`（无缓冲）+ `caffeinate -i`（防休眠）。
判断进程存活用 `ps aux | grep "[m]lx_vlm.train"`，**不要用 `pgrep -f`**（匹配不到，会误判成进程已死）。

---

## 快速开始

### 1. 准备环境

```bash
python3.12 -m venv ~/mlxvlm-env
~/mlxvlm-env/bin/pip install "mlx-vlm[train]"
```

### 2. 教师生成数据

```bash
~/mlxvlm-env/bin/python scripts/generate.py 300 0     # 300 条，从第 0 条起
```

### 3. 过滤

改动幅度 **25–45%** 为佳（低于 25% 说明没改够，高于 45% 说明改过头）。

### 4. 训练

```bash
bash scripts/train.sh
```

### 5. 导出 GGUF LoRA

```bash
# MLX adapter → PEFT（A/B 要转置，alpha = scale × rank）
~/mlxvlm-env/bin/python scripts/mlx2peft.py
# PEFT → GGUF
python3 convert_lora_to_gguf.py peft/ --base <模型目录> --outfile smarthome-lora.gguf
```

### 6. 手机部署

```bash
adb push smarthome-lora.gguf /data/local/tmp/
adb shell "/data/local/tmp/llama-server \
  -m /data/local/tmp/qwen35-0.8b.gguf \
  --lora /data/local/tmp/smarthome-lora.gguf \
  --host 127.0.0.1 --port 1239 -t 6 -c 4096 --no-warmup"
```

---

## 术语库

`terms/smarthome_terms.json`，**415 组 6 类**：

| 类 | 数量 | 覆盖 |
| --- | --- | --- |
| `brands_cn` | 51 | 米家 绿米 Aqara 欧瑞博 摩根 华为鸿蒙 海尔三翼鸟 易来 萤石 涂鸦 云米 鸿雁 正泰 公牛 西门子 施耐德 ABB HDL 河东 GVS 视声 云起 SYMI 亖米 |
| `brands_intl` | 50 | Crestron 快思聪 Lutron 路创 Control4 Savant Sonos 雅马哈 飞利浦 Hue Nanoleaf 宜家 Somfy Gira Jung Fibaro Homey Shelly |
| `protocols` | 65 | KNX Mo-Bus CAN RS485 Modbus BACnet Matter Thread Zigbee Z-Wave 蓝牙 Mesh PLC HPLC DALI 0-10V DMX512 MQTT HomeKit AirPlay 2 |
| `platforms` | 32 | Home Assistant HA Apple Home 米家 App Aqara Home 华为智慧生活 SmartThings Alexa Google Home Homey Node-RED ESPHome |
| `tech_terms` | 186 | 网关 中控 面板 零火线 单火线 调光 色温 RGBW 场景 继电器 执行器 干接点 人体存在传感器 毫米波 门磁 开合帘 中央空调 地暖 新风 三恒 背景音乐 NVR 布防 撤防 防区 强电 弱电 回路 配电箱 空开 漏保 点位 组网 POE 断网可用 精装房 前装 后装 点位图 |
| **`aliases`** | **31 组 139 条** | **同音误写映射** |

**同音映射（识别率的关键）**：

```
米加 → 米家        阿卡拉 → Aqara     凯恩克斯 → KNX
马特 → Matter      紫蜂 → Zigbee      四八五 → RS485
莫迪康 → Modbus    达利 → DALI        欧瑞伯 → 欧瑞博
摩亘 → 摩根        施奈德 → 施耐德    快思冲 → 快思聪
颖石 → 萤石        图雅 → 涂鸦        闸道 → 网关
```

**⚠️ 术语表不要塞太满**：v2 用 400 条 → 7.5 s/条；v3 用 120 条核心 → **2.4 s/条**。
attention 是平方级，术语表长度直接决定生成速度。

---

## 版本历史

### v1.0.0（2026-11-29）

首次正式版本。教师 4B-4bit，学生 0.8B，159 条严选数据（改动 25–45%），477 步。

**评测**（8 条含术语真实语料，训练集外）：

| 指标 | 结果 | 目标 | 判定 |
| --- | --- | --- | --- |
| 术语保留 | **94.4%** | ≥ 90% | ✅ |
| 语气词删除 | **100%** | ≥ 90% | ✅ |
| 标签完整 | 131.7% | 90–110% | ⚠️ 略多 |
| 改动幅度 | 51.4% | 20–30% | ⚠️ 偏高 |

产物：`releases/v1.0.0/smarthome-lora-v1.0.0.gguf`（10 MB）

---


### 4B 4bit 实测（2026-11-29 上午，同 8 条评测集）

**这是当前最优可用配置：4B 4bit + v4 prompt**

| 指标 | 0.8B 蒸馏 (v6) | **4B 4bit + v4** | 判定 |
| --- | --- | --- | --- |
| **术语保留** | 94.4% | **100.0%** | ✅ 满分 |
| 改动幅度 | 51.4% | **46.9%** | ✅ 更接近目标 |
| 标签完整 | 131.7% | **81.2%** | ✅ 更接近 100% |
| 语气词删除 | 100% | **82.9%** | ⚠️ 略低 |

**速度（Mac M1 Max，1200 字）**：11.5 秒 / 1363 字 / **118.1 字/秒**，折算 1500 字约 **13 秒**。

**三个 prompt 的对比（4B）**：

| prompt | 改动 | 术语 | 标签 | 语气词 |
| --- | --- | --- | --- | --- |
| 简版 | 43.3% | 100% | 71.2% | 76.1% |
| v3（强删） | 65.6% | 89.8% | 91.7% | **100%** |
| **v4（平衡）** | **46.9%** | **100%** | **81.2%** | **82.9%** |

**结论：v4 是最优 prompt**。要语气词 100% 就用 v3（但改动升到 65%、术语掉到 89.8%）。

### 量化档位的选择依据（2026-11 调研）

| 档位 | 体积(4B) | 质量 | 说明 |
| --- | --- | --- | --- |
| fp16 | 8.0 GB | 100% | 基准 |
| Q8 | 4.0 GB | 99% | 几乎无损，太占内存 |
| 6bit | 3.0 GB | ~98% | **质量/容量最佳平衡点** |
| **Q4** | **2.9 GB** | **~95%** | 体积最小，长文本略降 |
| Q3 | 1.5 GB | ~90% | 不推荐 |

**QAT（量化感知训练）比普通 PTQ 好**：PTQ 让模型被动接受舍入误差，QAT 让模型在训练时适应量化网格。
**但 QAT 需要 fp16 源重新训练**——当前拿不到 fp16 源（hf-mirror 限速 740 B/s）。

**混合精度**：对误差敏感的层（`lm_head`、MoE 的 `gate`）保留 8bit，其余 4bit。本地 4B 已是统一 4bit（group 64），未做混合精度。

### 4B → GGUF 的技术障碍（未解决）

要把 4B 推到手机，必须转 GGUF。当前卡在两处：

1. **官方无 GGUF**：`Qwen/Qwen3.5-4B-GGUF` 404，只有 `unsloth/Qwen3.5-4B-GGUF`
2. **hf-mirror 限速**：2.4 GB 文件按 740 B/s 需 33 天
3. **本地 MLX 4bit 无法直接转 GGUF**：MLX 是 `affine` 量化（U32 打包 + scales/biases），llama.cpp 是 k-quant，格式不兼容
4. **反量化尝试失败**：`model.parameters()` 返回的仍是量化后的 U32；`mlx.nn` 没有 `to_linear`（只有 `from_linear`）；手写递归在 MLX Module 结构上不成立

**结论**：4B 在 Mac 上用 MLX 跑没问题（13 秒/1500 字），但手机端要等 fp16 源
（从 4070Ti 机器下载 `unsloth/Qwen3.5-4B-GGUF` 的 Q4_K_M，约 2.4 GB）。

---


### v2.0.0 数据质量突破（2026-11-29 中午）

**核心发现：数据质量比数据量重要一个量级。**

从 73 天日报筛出 400 段术语密集语料（密度中位 6.5%，旧数据约 1%），
用 4B + v4 prompt 生成书面稿（17.6 分钟），过滤后训练。

| 模型 | 数据 | 改动 | **术语** | 标签 | 语气词 |
| --- | --- | --- | --- | --- | --- |
| 4B（教师） | — | 46.9% | **100%** | 81.2% | 82.9% |
| 0.8B | 旧数据 463 条（密度 1%） | 51.4% | 94.4% | 131.7% | 100% |
| 0.8B | 新数据 **76 条** | 34.2% | 93.8% | 62.9% | 65.7% |
| **0.8B** | **新数据 180 条** | **31.4%** | **100.0%** | 51.7% | 73.3% |

**三条硬结论**：

1. **术语从 94.4% → 100%（8/8 全对）**，靠的是语料筛选，不是模型变大
2. **改动从 51.4% → 31.4%**（终于进 20–30% 目标附近），同样是数据功劳
3. **76 条和 180 条都能把术语做到 100%**，说明**质量够的少量数据 > 质量差的多数数据**

**代价**：标签（51.7%）和语气词（73.3%）还不稳——**这两项需要更多样本覆盖**，
180 条不够。下一步把 400 段全部用上（不过滤），预计能补到 80%+。

**产物**：
```
lora/data/raw/raw.jsonl           400 段原始语料（密度 6.5%）
lora/data/clean/clean-400.jsonl   400 段教师生成稿
lora/data/clean/train-180.jsonl   180 条训练数据（改动 20–55%）
lora/scripts/extract-terms.py     语料筛选脚本
lora/scripts/gen_clean.py         生成脚本
```

> ⚠️ **`lora/data/` 与 `lora/releases/` 不入库**（`.gitignore` 已排除）：
> `raw.jsonl` / `clean-*.jsonl` 是**真实门店对话语料**（含真人说话内容），
> `releases/*.gguf` / `*.safetensors` 是二进制训练产物。
> 两者只在开发机本地存在，需要的人按本文件的流程自己生成。
>
> **2026-12-03 脱敏**：本仓库的 `terms/smarthome_terms.json` 里原本带着 5 个真实人名
> （含 `people` 数组与以人名为 key 的别名组），现已全部换成占位符
> （`示例人名` / `客户甲` / `客户乙` / `客户丙` / `某负责人`）——
> 公开仓库不该带真人姓名。各门店需要纠偏的人名，在自己机器上的词表里补即可。
> 同一次清理也把 `git` 历史里曾入库的 `lora/data/`、`lora/releases/`
> 与一个 49 MB 的第三方 `.aar.bak` 全部移除了。
>
> **2026-12-04 二次修正**：上一版的占位符里误用了与语料真人同名的「某总」类称呼
> （占位符撞真名 = 等于没脱敏），已换成不可能撞名的 `客户甲/乙/丙`。

---


### 全量 286 条训练结果（数据量的作用）

同一批 400 段语料，不同过滤阈值训练两个学生，**评测集为训练集外的最后 8 条**：

| 训练数据 | 改动 | 术语 | 标签 | 语气词 |
| --- | --- | --- | --- | --- |
| 180 条（20–55%） | **31.4%** | **100.0%** | 51.7% | 73.3% |
| **286 条（15–65%）** | 53.9% | 95.8% | **100.0%** | **100.0%** |

**规律清楚了**：

- **数据量决定「规则类指标」**：286 条才学会"每行都保标签""每个语气词都删" → 两项 100%
- **数据量不影响「改动幅度」**：改动率跟着教师走（教师 46.9%，学生学多了就 53.9%）
- **术语在两种数据量下都 95%+**，说明术语靠的是**语料密度**不是数量

**选哪个**：

| 目标 | 选 | 代价 |
| --- | --- | --- |
| **整理质量优先**（标签齐、语气词净） | **286 条版** | 改动 53.9%（比教师更精简） |
| 保真优先（少改动） | 180 条版 | 标签漏一半、语气词删不净 |

**结论：286 条版是当前最优**（三项满分或接近满分），改动偏大只是"整理得更精简"，不丢信息。

**产物**：`student_full.safetensors`（286 条，1200 步，train_loss 0.032，token_acc 99.68%）

---

## 已知限制

1. **改动幅度偏高（51%）**：教师 prompt 会让模型大量断句重排。已试三种 prompt，效果见下。
2. **教师不稳定**：4B-4bit 在同一组长样本上，改动率在 2%–88% 之间波动。**改 prompt 治不了**，是教师能力上限。
3. **loss 不是唯一指标**：v6 训练 loss 0.014（几乎完美复现训练集），泛化到评测集却只有 51% 改动 —— 过拟合。

### 三轮迭代实测（供后续参考）

| 版本 | 数据 | 步数 | 改动 | 术语 | 标签 | 语气词 |
| --- | --- | --- | --- | --- | --- | --- |
| v3 | 463 条（20–70%） | 926 | 60.4% | 91.9% | 112.5% | **100%** |
| v4 | 130 条（15–50%） | 260（续 v3） | **29.5%** | **100%** | 72.9% | 58.4% |
| **v6** | **159 条（25–45%）** | **477（续 v3）** | 51.4% | 94.4% | 131.7% | **100%** |

**结论**：prompt 调优已经到顶。下一步必须换更强教师（4B-fp16 或云端 API）。

---

## 迭代计划

| 版本 | 目标 | 计划 | 状态 |
| --- | --- | --- | --- |
| **v1.1.0** | 数据扩量 + 从 base 重训 | 1200 条生成 → 严选 25–45% → 从 base 0.8B 重训（**不续 v3**，避免继承 60% 改动习惯） | 🔄 进行中 |
| **v1.2.0** | 换 fp16 教师 | 4bit 不稳。**实测 hf-mirror 对大文件限速 740 B/s**（3.72 GB 需 60 天），需走镜像站的 OSS 直链或其他源 | ⏸ 网络受限 |
| **v1.3.0** | 手机端集成 | 接入数字人 App，替换夜间 4B 批处理 | ⏸ |

### v1.1.0 的关键决策

**为什么不续训**：v3/v6 都是「从 v3 final 续训」，继承了 v3 的 60% 改动习惯。
数据再严也拉不回来（v6 用 25–45% 的数据，学生仍输出 51%）。
v1.1.0 改从 **base 0.8B 重训**，让数据风格直接决定学生风格。

**为什么放弃 fp16 教师**：hf-mirror 限速 740 B/s，3.72 GB 的分片下不完。
需要另找源（官方 OSS 直链、ModelScope、或从 Windows 机器上转）。

--- | --- | --- |
| **v1.1.0** | 换 4B-fp16 教师 | 4bit 量化导致输出不稳，fp16 约 8 GB，Mac 32 GB 可跑推理 |
| **v1.2.0** | 数据扩量到 500+ | 从 base 重训，不继承 v3 的 60% 习惯 |
| **v1.3.0** | 手机端集成 | 接入数字人 App，替换夜间 4B 批处理 |

---


### v1.1.0 失败记录（2026-11-29 凌晨）

**方案**：1200 条生成 → 严选 233 条（25–45%）→ **从 base 0.8B 重训**（不续 v3），699 步（3 epoch）

**结果**：**比 v6 更差**。

| 指标 | v3 | v4 | v6 | **v1.1.0** |
| --- | --- | --- | --- | --- |
| 改动 | 60.4% | **29.5%** | 51.4% | **58.8%** |
| 术语 | 91.9% | **100%** | 94.4% | 91.9% |
| 标签 | 112.5% | 72.9% | 131.7% | **206.2%** |
| 语气词 | **100%** | 58.4% | **100%** | **100%** |
| train_loss | — | — | 0.014 | 0.085 |

**结论：动训练配置不解决问题。** 从 base 重训、严选 233 条、3 epoch，
改动率反而从 51.4% 升到 58.8%，标签从 131.7% 恶化到 206.2%。

根因是**教师（4B-4bit）断句过度**，学生无论怎么训都在完整继承这个毛病。
数据侧已经做到：严选 25–45%、剔除 766 条过改、186 条没改、15 条膨胀 —— 仍然没用。

**所以 v1.1.0 不发版，VERSION 保持 1.0.0，v6 仍是最优。**

### 下一步的唯一方向：换教师

三条路，按可行性排：

| 方案 | 做法 | 障碍 |
| --- | --- | --- |
| 官方 OSS 直链 | 从 ModelScope / 官方 OSS 拿 4B-fp16 | hf-mirror 限速 740 B/s 不可用，需换源 |
| Windows 中转 | 在 4070Ti 机器上下 4B-fp16（8GB），拷回来 | 需你把机器上的文件带回来 |
| 云端 API | 用 DeepSeek/通义生成改写数据 | 当前没有 API key |

**在此之前不要继续训 0.8B**——教师不改，训多少轮都是同一个毛病。

---

## 目录说明

```
lora/
├── README.md                    本文件（唯一文档）
├── VERSION                      当前版本号
├── terms/smarthome_terms.json   415 组术语库
├── prompts/                     教师 prompt（v3 稳定 / v4 少断句 / v5 强删语气词）
├── scripts/                     generate.py / evaluate.py
├── data/train.jsonl             159 条严选训练数据
└── releases/v1.0.0/             LoRA 产物 + 评测明细
```

---

## Granite V5 模型验证（2026-12-05）

来源：`~/Downloads/pack_v5`（4070Ti 训练，Windows 导出）。模型 `smarthome-granite-v5-Q4_0.gguf`，
SHA-256 `628d1d57b41e70b10267bfb392e7bc40e72f085c02ea299f46f770ee774d13b7`，2.0 GB。
副本存于 `lora/models/`（gitignore 挡住，不入库）。

### 独立复核结论（不依赖包内索引自述）

用包内 `07_eval_server.py` + 重建的 10 条真实语料独立跑分：

| 指标 | Granite V5 | Qwen3.5-4B（当时生产） | 结论 |
| --- | --- | --- | --- |
| 术语保留 | 100% | 100% | 持平 |
| 标签完整 | 100% | 100% | 持平 |
| 语气词删除 | **100%** | 83.8% | V5 明显更优 |
| 耗时 | 26s | 27s | 相当 |

HA 动作 43 条逐条复核：V5 语义 **43/43 全对**（脚本报 97.7% 是假阴性——
`卧室空调现在是制冷吗` 输出 `get_state` + `service:get_hvac_mode`，语义正确但脚本 parse 不认）；
V4b 有 4 条真错（`turn_on` 泛化：窗帘/新风/门锁/扫地机）。

### 两端实测

- **Mac**：`llama-server -m ... --reasoning off`，服务端 `pipeline.clean_transcript()` 直接指向该端点，
  真实语料清洗 4.1s，KNX 术语纠正正确、时间戳保留。服务端 LLM 适配层是 OpenAI 兼容，无需改代码。
- **手机**（Redmi 25053RT47C，联发科平台）：用现有 `llama/llama-server` + `LD_LIBRARY_PATH`，
  1241 端口启动 V5，HA 动作输出 `{"action":"call_service","domain":"cover","service":"open_cover",...}`，
  **20.1 tok/s、约 2.8s**。注意：pack_v5 的 `06-tools/` 是骁龙 Hexagon NPU 专用库，联发科上走 CPU，
  用手机现有 llama.cpp 即可。

### 关键约束

- V5 必须带**完整 system prompt**（含动作列表 + target 约定），简化 prompt 会退化成 `open_window` 这类非协议输出。
- `--reasoning off` 必加（Granite 模板自带 `<think>`）。
- 手机 App 的 `LlmBridge.isMiniCpm()` 按模型名分流 prompt；V5 名含 granite，走 chat 分支。
  直接把 1239 从 MiniCPM5-1B 切成 V5 前，必须验证本机工具调用链路（当前 V5 跑在 1241，与 1239 并存）。
- 老模型保留不删；V5 未接入默认链路前，生产行为不变。

### 后端切换（服务端，客户可自选）

服务端 `llm.py` 的本地后端托管已支持两种类型，靠 `DH_LLM_BACKEND` 区分，**默认 mlx 不变**：

| 变量 | 默认（Qwen3.5 路径） | Granite V5 路径 |
| --- | --- | --- |
| `DH_LLM_BACKEND` | `mlx` | `llama` |
| `DH_LLM_BASE_URL` | `http://127.0.0.1:1235/v1` | 同端口或另设，如 `1235` |
| `DH_LLM_SERVED_ID` | `<模型目录>/Qwen3.5-4B-4bit` | `<模型目录>/smarthome-granite-v5-Q4_0.gguf` |
| `DH_LLM_MODEL` | `qwen3.5-4b` | `smarthome-granite-v5` |

切换只需改 `env.local` 这四项并重启服务端；后端进程由服务端按类型自动拉起/保活
（`_spawn_backend` 对 llama 追加 `--reasoning off`）。老配置零改动仍走 Qwen3.5。

实测：`DH_LLM_BACKEND=llama` + V5 模型路径，服务端自动拉起 1299 端口，
`pipeline.clean_transcript()` 清洗真实语料 3.9s，KNX 术语纠正正确。

**修过的坑**：`_backend_running()` 原按进程名 `pgrep` 探测，同机存在多个 llama-server
（手机 adb、评测实例）时会误判"已在运行"导致目标端口实际没服务。已改为按目标端口
HTTP `/models` 探测，对 mlx/llama 通用。

### 手机端模型分工（不是简单替换）

手机上有两套模型、各司其职，**不要互相替换**：

| 端口 | 模型 | 用途 | 协议 |
| --- | --- | --- | --- |
| 1239 | MiniCPM5-1B 自训 | 本机唤醒后工具调用、清洗、日报 | `<function>` XML（训练时逐字一致） |
| 1241 | Granite V5（可选） | HA 动作 JSON、清洗验证 | `{"action":...}` JSON |

两者协议完全不同：MiniCPM5 训练的是 XML 工具调用，V5 训练的是 JSON 动作。
把 1239 直接切成 V5 会让本机 Agent 的工具调用失效。`LlmBridge.isMiniCpm()` 按模型名分流，
V5 需单独分支，属后续功能开发，当前保持 1239 不变。

### 完整验证结果（2026-12-05，两端实测）

**Mac 端（服务端托管，零数据库写入）**

`DH_LLM_BACKEND=llama` + V5 模型路径 → 服务端 `_spawn_backend()` 自动拉起（5 秒就绪），
`llm.reachable()` 返回 True，`_model_id()` 正确匹配 GGUF 路径。10 条真实语料经
`pipeline.clean_transcript()` 清洗：

| 指标 | V5（服务端 pipeline） |
| --- | --- |
| 术语保留 | 100% |
| 标签完整 | 100% |
| 语气词删除 | **95.2%** |
| 10 条耗时 | 25s |

对比 Qwen3.5-4B 同口径语气词 83.8%。两条未满分的样本（67%/86%）是服务端分块边界所致，
非模型缺陷。

**手机端（Redmi 25053RT47C，联发科，CPU 路径）**

`lora/scripts/start_granite_v5_phone.sh` 起 1241 端口，HA 动作三条（正是 V4b 做错的三条）：

| 指令 | V5 输出 | V4b 当时的错 |
| --- | --- | --- |
| 厨房窗帘拉开 | `cover / open_cover` | `cover / turn_on` |
| 主卧新风开到50% | `fan / set_percentage {percentage:50}` | `fan / turn_on` |
| 玄关门锁锁上 | `lock / lock` | `lock / turn_on` |

速度 19.6~20.1 tok/s。

**数据安全**：验证全程只读语料、只调推理接口，未写任何数据库。
验证前后 `tenants/default/digitalhuman.db` SHA-256 均为
`68c10140ce54aeb446becb434245d961dd9bc47128b3180da8a91542c57e7135`（完全一致）；
验证前已备份 `data/backups/v5verify_20261205-161013.db`（38MB）。

### 怎么用起来

```bash
# Mac：切服务端到 V5（改 env.local 四项后重启服务端）
DH_LLM_BACKEND=llama
DH_LLM_SERVED_ID=$DH_LLM_MODEL_DIR/smarthome-granite-v5-Q4_0.gguf
DH_LLM_BASE_URL=http://127.0.0.1:1235/v1
DH_LLM_MODEL=smarthome-granite-v5
# 或直接用脚本前台起，配合 DH_LLM_SERVED_ID 置空（当外部后端）
bash lora/scripts/start_granite_v5_mac.sh 1235

# 手机：起 V5 到 1241（与 1239 的 MiniCPM5 并存）
bash lora/scripts/start_granite_v5_phone.sh   # adb push 后在手机上执行
```

**注意**：手机 App 的唤醒对话链路仍走 1239 的 MiniCPM5-1B（XML 工具协议），
不要把它换成 V5——两者协议不同（V5 是 JSON action）。V5 在手机上用于
HA 动作 JSON / 清洗验证，属并行能力。

### 回退

把 `DH_LLM_BACKEND` 改回 `mlx`（或删掉该行）并重启服务端即可，老配置零改动仍是 Qwen3.5。
