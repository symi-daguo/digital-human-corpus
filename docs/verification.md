
---

## §50 安卓端装机验收（2026-12-02 立，因事故而来）

### 为什么加这一节

v1.3.10~v1.3.14 五个版本「编译通过、装机 Success、health ok、FATAL 0」，
但**一采集就崩**：

```
java.lang.UnsatisfiedLinkError: dlopen failed:
  library "libsherpa-onnx-jni.so" not found
    at com.k2fsa.sherpa.onnx.Vad.<clinit>
```

**旧验收为什么漏掉**：

1. `health` 能通是因为 Ktor 服务先起，**VAD 是采集启动那一刻才加载 so**
2. 装完 `logcat` 已经在滚后面的日志，`grep FATAL` 抓到的是**别的进程**
3. 只装了、没触发采集，根本没走到崩的那一行

### 必修项（缺一项就算没验）

```sh
D=<device>

# 1. 装
adb -s $D install -r app-arm64-v8a-release.apk

# 2. 【关键】native 库必须在 APK 里
unzip -l app-arm64-v8a-release.apk | grep 'lib/arm64.*\.so'
# 期望 ≥4 个，且必须有 libsherpa-onnx-jni.so
# 空 → 这一版一定崩，别装

# 3. 启动并等采集真正跑起来
adb -s $D shell am start -n com.symi.digitalhuman/.ui.MainActivity
sleep 15
adb -s $D logcat -d | grep "recordLoop 开始"
# 期望看到 "recordLoop 开始: session=NNN"
# 没有 → 采集没起，看下面的 VAD 日志

# 4. 【关键】VAD 加载成功（上次崩在这里）
adb -s $D logcat -d | grep -E "VadModelConfig|sherpa-onnx.*error"
# 期望有 VadModelConfig(...)，且没有 UnsatisfiedLinkError

# 5. 会话期间 FATAL 必须为 0（清一次 logcat 再看，避免抓到历史）
adb -s $D logcat -c && sleep 20 && adb -s $D logcat -d | grep -c "FATAL EXCEPTION"
# 期望 0

# 6. 真实录音（必须有人在说话）
curl -s -H "X-API-Key: $KEY" http://127.0.0.1:8089/api/v1/segments?limit=3
# 期望：最新段的 text 非空、status 至少 PENDING
# 全是空 text 或没有新段 → 采集链路断了

# 7. 清洗链路
curl -s -H "X-API-Key: $KEY" http://127.0.0.1:8089/api/v1/segments?limit=5
# 期望：至少一段 status=PROCESSED 且 cleaned 非空

# 8. 内存与温度
adb -s $D shell "dumpsys meminfo com.symi.digitalhuman | grep 'TOTAL PSS'"
adb -s $D shell "ps -A -o RSS,NAME | grep -E 'llama|digitalhuman'"
adb -s $D shell "dumpsys battery | grep temperature"
# 参考值（2026-12-02 实测）：App PSS 554MB / llama RSS 2.2GB / 电池 30~35°C

# 9. 两种模式切换
# 设置 → 运行模式 → 点「局域网 Mac」→ 出现 Mac 服务连接项 → 切回「本机」
# 期望：切换后右上角从「已保存」变「未保存」，再保存回「已保存」
```

### 9.1 运行模式必须**真的存得下来**（2026-12-03 补）

> 这条以前是**不可能通过**的：`SettingsStore.update` 连 `mode` 形参都没有，
> `K.mode` 全仓只有读、没有写 → 「局域网 Mac」永远存不下来，App 锁死在 LOCAL。
> 设置页点「局域网 Mac」→ 保存 → 重启后又变回「本机」，而 UI 全程看不出异常
> （保存按钮照样变灰、顶部照样显示「已保存」）。

**必须跨进程重启验证**，只看界面不算数：

```sh
# 1. 设置页切到「局域网 Mac」→ 保存
# 2. 强杀 App（不是切页面，是真的杀进程）
adb -s $D shell "am force-stop com.symi.digitalhuman"
# 3. 重新拉起
adb -s $D shell input keyevent KEYCODE_WAKEUP
adb -s $D shell wm dismiss-keyguard || true
adb -s $D shell am start -W -n com.symi.digitalhuman/.ui.MainActivity
# 4. 读服务端实际生效值（不是 UI 显示值）
adb -s $D forward tcp:8089 tcp:8089
curl -s http://127.0.0.1:8089/api/v1/settings | python3 -c "import sys,json;print(json.load(sys.stdin)['mode'])"
# 期望：LAN（切回本机后应再读出 LOCAL）
```

同样的验收适用于「唤醒后由谁应答」（agentTarget）与「每批清洗条数」（cleanBatchSize）
—— 这三个字段以前**改了等于没改**。

### 端口转发会掉

App 重启后 `adb forward` 失效，表现为 `curl 127.0.0.1:8089` 完全没响应（连 HTTP 头都没有）。
**不是 App 崩了**，先重做 forward：

```sh
adb -s $D forward --remove-all
adb -s $D forward tcp:8089 tcp:8089
adb -s $D forward tcp:1239 tcp:1239
```

### 云端 IP / 内网 IP 的边界

设置页「Agent 接入」会显示手机内网 IP，「Mac 服务连接」会显示用户填的中转地址。
**这是 UI 给客户配置用的，不是交付物**。红线是：

- **仓库代码里**：`git grep "124.223|192.168"` 必须为 0
- **对外材料里**：截图要打码

实测 2026-12-02：代码里 `relayAddress` 默认值为空字符串，云主机 IP 只存在用户手机的 DataStore 里。

---

## §51 1B 自训清洗模型全链路验收（2026-12-03）

### 一、转换器必须做 q/k 行置换（否则模型全废）

判据不是「能加载能生成」，而是**输出质量**：

```sh
# ① 转换后转 GGUF 并起服务
python3 tools/training/hf_to_gguf.py --hf out/fused --template $TPL --out out/ft.gguf
llama-quantize out/ft.gguf out/ft-Q4_K_M.gguf Q4_K_M
llama-server -m out/ft-Q4_K_M.gguf --host 127.0.0.1 --port 8965 -t 8 -c 4096 --jinja

# ② 真盲测（手机当天未上传的段 → 天然不在训练集）
python3 tools/training/eval_real_blind.py --model out/ft-Q4_K_M.gguf \
  --source phone --phone-port 8089 --port 8965 --n 200 --no-server \
  --sys-prompt-file lora/prompts/clean_strong_v1.txt --out out/blind.json
```

| 指标 | 未置换（错） | 已置换（对） |
|---|---|---|
| 有输出 | 151/200 | **200/200** |
| 术语保留率 | 0.738 | **0.983** |
| 客服话术命中 | 40% | **0%** |
| 崩坏合计 | 76% | **2%**（逐条核对全为检测器误报） |

定位手法（可复用）：把**官方基线 GGUF** 与**你的 HF 权重**逐行做相关，
若「官方第 i 行 ↔ HF 第 best[i] 行」而 best 不是原位、却有规律排列 → 置换问题。

### 二、推理协议

- 1B 走 **`/completion` + 手工拼 prompt**（App 侧 `LlmBridge.forwardCompletion`）。
- 不能走 `/v1/chat/completions`：MiniCPM5 的模板会给 assistant 起始追加
  `<think>\n\n</think>\n\n`，而训练时没有 → 输出为空。
- prompt 形态（与 mlx_lm 训练渲染逐字一致）：
  ```
  <|im_start|>system\n{系统提示}<|im_end|>\n
  <|im_start|>user\n[HH:mm] [说话人N] {原文}<|im_end|>\n
  <|im_start|>assistant\n
  ```

### 三、真机端到端（红米 25053RT47C，Android 15）

```sh
# ① 推模型（688MB）
adb -s $D push out/ft-Q4_K_M.gguf /data/local/tmp/smarthome/models/minicpm5-1b-ft-Q4_K_M-v2.gguf
# ② 起服务（脚本：lora/kit/scripts/start-phone-mc1b.sh）
adb -s $D shell "sh /data/local/tmp/smarthome/start_mc1b.sh 4096 4"
# ③ 确认 App 走的是 1B 通道
curl -s http://127.0.0.1:1239/props | tr ',' '\n' | grep model_path
#   → models/minicpm5-1b-ft-Q4_K_M-v2.gguf（App 按路径里的 minicpm 自动切协议）
# ④ 换模型后重洗历史段
curl -s -X POST http://127.0.0.1:8089/api/v1/segments/reclean -H "X-API-Key: $KEY" -d '{}'
#   → {"cleared":506,"started":true}
```

实测：506 段重洗，1B 逐段处理（≈1 秒/段），抽样结果：

| 原文 | 清洗稿 |
|---|---|
| 就是我们希望的是整个交互会有一种真实的感觉，就好像是现实世界的这种真实效果。 | 我们希望整个交互具备一种真实感，仿佛现实世界所呈现的真实效果。 |
| 你先完成本项目的get up的仓库提交，再继续开发，避免好恢复。 | 您需完成项目获取 Up 仓库提交，并继续开发，以避免恢复。 |
| 我看到草个APP还冷清啊？冷静我们就走了。 | 我看到草个 APP 还在冷清。 |

⚠️ 已知瑕疵：1B 偶尔给正文加 Markdown 粗体（`**立刻**`），日报页会显示成字面星号。

---

## §52 训练前脱敏闸门验收（2026-12-03，永久生效）

> 红线：真实隐私数据一律不进训练集。脱敏没过 → 不许开训。

### 闸门工具

`tools/training/sanitize_audit.py`（三段式，每段留证）：

```bash
python3 tools/training/sanitize_audit.py \
  --sanitizer <内部>/corpus-minicpm5/scripts/sanitize.py \
  --in  data/raw/xxx.jsonl --out data/sanitized/xxx.san.jsonl
# 退出码 0 = 可以开训；1 = 不要开训
```

### 本轮实测（7 个语料文件）

| 语料 | 样本 | 脱敏后 | 残留扫描 |
|---|---|---|---|
| corpus_all（win 全量） | 11,888 | 11,888 | ✅ 干净 |
| phone_full（teacher 蒸馏） | 2,698 | 2,698 | ✅ 干净 |
| real_voice（真机口语·教师弱改写） | 3,999 | 3,999 | ✅ 干净 |
| real_voice_strong（真机口语·强改写） | 2,398 | 2,398 | ✅ 干净 |
| tool_data（工具调用合成） | 2,330 | 2,330 | ✅ 干净 |
| domain_chat（行业/知识/路由） | 1,200 | 1,200 | ✅ 干净 |
| v10_clean（v10 风格补充） | 663 | 663 | ✅ 干净 |

**终检：24,918 行递归扫描 → 残留 0 处**（手机号 / 真人名 / 密钥 / 本机路径全查）。

### 本轮补录的 13 个真人称呼（原来漏网）

| 类别 | 项数 | 出现次数 | 判定依据 |
|---|---|---|---|
| 本人昵称（含同音变体） | 1 | 208 | 语料里反复出现的自称呼 |
| 门店 / 客户侧具体人 | 11 | 3~120 | 出现在门店、电信、营销语境，能从上下文指到具体的人 |
| 既是品牌名也是人称呼 | 1 | 13 | 需按上下文判定，不能一刀切 |

**词表本身在内部工作区，不入公开仓库**（把真名放进公开仓库等于公开它）。
本文只保留计数与判定方法，**不保留字面**——上一版这里列了全名，等于自己把词表公开了。

### 工具本身踩到的三个坑（都会导致「以为干净，其实没干净」）

1. **只洗白名单字段** → 真实人名藏在 `heading` / `file` / `category` 里。
2. **只洗顶层** → 真实人名藏在嵌套的 `meta` 里（`.meta.heading` / `.meta.file`）。
   → 现在是**递归洗所有字符串叶子**（`md5`/`source`/`tools` 除外）。
3. **机器生成的结构化内容被当自由文本处理** → `<function …>` 被当 HTML 标签整段剥掉；
   受控 system prompt「你是智能家居管家」被改成「某智能家居公司管家」。
   → 这两类先换哨兵、脱敏后再换回来。

另：引擎正则漏掉的形态（邮箱紧贴中文时匹配不到）由工具自己补掩码；
中文人名**不做泛化替换**（泛化正则会把「客厅总」「汇总」全洗掉），
只按显式词表掩码 + 出「疑似人名复核清单」给人看。

---

## §53 多任务域（清洗 + 对话/工具调用）验收（2026-12-03）

### 数据集（full6）

| 项 | 值 |
|---|---|
| 合并后 | 13,288 → 去重 **9,231** |
| 清洗域 | 5,599（真机口语改写 + teacher 蒸馏 + v10 风格） |
| 对话域 | 3,632（工具调用 2,330 + 行业/知识/路由 1,200 + 术语 316） |
| 清洗域改写幅度 | 中位 **50.1%** |
| 超长过滤 | 丢 257 条（最长 4,501 token）——不丢会 NaN |
| 跨集泄漏 | **0** |

### 训练

- **第 280 步 NaN**（第 4 轮）→ 根因：超长样本被截到 1024 后 **assistant 段整段被切掉**，
  标签全是 -100 → loss = 0/0 = NaN → 权重全 NaN。
  修法：`build_dataset.py --max-tokens` 训练前过滤 + 训练脚本加 NaN 护栏。
- 修后 3,000 步 **NaN 计数 0**。

### 工具调用（held-out：40 条控制 + 366 条负样本）

| 阶段 | 控制样本准确率 | 说明 |
|---|---|---|
| 第一版数据 | 42.5% | 区域乱填（模型一律填「客厅」）+ 14/40 不出调用 |
| 修数据后 | 待复测 | 区域只在句中出现时标注；工具样本 860→2,030、知识样本 2,212→1,200 |

### ⚠️ 部署级结论：`llama-server` **不能**加 `-sp`（2026-12-04 更正）

MiniCPM5 词表里 `<function`(18) `</function>`(19) `<param`(20) `</param>`(21) 是
**CONTROL token**，llama.cpp 默认不打印 control token →
工具调用被剥成 ` name="control_device"> name="area">厨房…`（**准确率直接掉到 0%**）。

上一版在这里写「加 `-sp` 即恢复」——**实测是错的**。`-sp` 确实能把标签打出来，
但手机（build 12843）与 Mac（build 12774）两版 llama.cpp 都会把整个输出打成
`******` 垃圾，清洗域与对话域一起废掉。详见下文 §「`-sp` 不可用」。

→ 结论：**结构化 XML 工具调用这条路在当前 llama.cpp 上走不通**。
改走**自然语言意图**（模型直接说「将客厅灯光打开」），由 Hermes 规则层解析，
实测 14/14 = 100%。

### 清洗能力（上一版模型，已在真机验证）

真机盲测 200 段（当天 LOCAL 未上传 → 天然不在训练集）：
有输出 151→**200/200**；术语保留 0.738→**0.983**；客服话术 40%→**0%**；崩坏 76%→**2%**（逐条核对全为检测器误报）。

### 已知边界

- 1B 不做日报总结 → 挪到桌面端，手机留规则版兜底。
- 术语纠正仍弱 → 留给 4B。
- 离线设备控制的**执行端**（HA 凭据放手机上）还没做——产品/安全决策，待定。

---

## §54 明日接续清单（2026-12-04 早上）

> 2026-12-03 23:xx 按用户要求给 Mac 设了 **00:41 自动关机**，第 5 轮训练会被打断。
> 状态与接续步骤如下（checkpoint 每 100 步存一次，不会丢）。

### 训练状态

| 项 | 值 |
|---|---|
| 轮次 | 第 5 轮（`data/full6` / `out6`，3000 步 / lr 5e-5 / GA 4） |
| 关机时进度 | 约 **1,700~2,000 / 3,000 步**（NaN 计数 0 ✅） |
| checkpoint | `mlx-train/out6/v2/0XXXX00_adapters.safetensors`（每 100 步一个） |
| 日志 | `/tmp/dh-chain6.log`（含完整 loss 轨迹） |

### 早上按这个顺序做

```bash
cd "$WORK"                       # 工作目录（见 tools/training/pipeline.sh 的 WORK 默认值）
# ① 先把最后一个 checkpoint 落成 fuse 认的 adapters.safetensors
ls -t out6/v2/000*_adapters.safetensors | head -1
cp "$(ls -t out6/v2/000*_adapters.safetensors | head -1)" out6/v2/adapters.safetensors
# ② fuse + 转 GGUF（注意：转换器已带 q/k 行置换，别改）
DATA=data/full6 OUT=out6 N=40 bash <repo>/tools/training/pipeline.sh build
# ③ 工具调用评测（手机端 llama-server **不要**加 -sp：能打印 CONTROL token，
#    但两版 llama.cpp 都会把输出打成 ****** 垃圾）
python3 <repo>/tools/training/eval_tool_call.py --model out6/minicpm5-1b-ft-Q4_K_M.gguf \
  --data data/full6/test.jsonl --protocol completion --port 1239 --n 120
# ④ 清洗盲测（Mac，/completion 协议）
python3 <repo>/tools/training/eval_real_blind.py --model out6/minicpm5-1b-ft-Q4_K_M.gguf \
  --source phone --phone-port 8089 --port 8981 --n 200 --no-server \
  --sys-prompt-file <repo>/lora/prompts/clean_strong_v1.txt
```

### 手机端现状（已锁屏）

- llama-server：1B `minicpm5-1b-ft-Q4_K_M-v3.gguf`（**带 -sp**），端口 1239，RSS 1.26GB。
- App：**v1.3.48** 已安装，采集循环在跑。
- 内存：MemAvailable 3.86GB / 11.5GB ✓；日志最大 96KB ✓；logcat 已清空。

### 未决事项（需要产品/安全决策）

1. **离线设备控制的执行端**：1B 能出结构化工具调用（XML），但**谁来执行**还没定——
   手机端要控制设备就得把 HA 凭据放到手机上（安全边界问题）。
   当前形态：HA 控制仍由桌面端 Hermes 的确定性规则层负责（`server/app/ha_client.py` 明确只读）。
2. **日报总结**：1B 做不了 → 挪到桌面端，或手机端保留规则版兜底。
3. **术语纠正**（凯恩克斯→KNX 这类）：1B 明显弱 → 留给 4B。

---

## §55 2026-12-04 真机复评：Mac 侧评测数字作废，1B 达标

### 一、Mac 上的 llama.cpp 跑不了 MiniCPM5

| 运行时 | 官方基线 GGUF | 我们转换的 GGUF（未置换 / 置换） |
|---|---|---|
| Mac llama.cpp **1.1.0 (b12774)** | ❌ `******` 垃圾 | ❌ 垃圾 |
| 手机 llama.cpp **1.1.0-dev (b12843)** | ✅ 正常 | ✅ 两者都正常 |

⇒ **2026-12-03 在 Mac 上跑出来的所有数字（76% 崩坏、2%、42.5%、0%）都是这台机器的 bug。**
⇒ **评测必须在手机上跑**（本节所有数字都来自手机）。

### 二、1B 在真机上的实测（当前线上模型 = 第 3 轮产物）

**清洗（真机盲测，200 段当天未上传 → 天然不在训练集）**

| 指标 | 结果 |
|---|---|
| 有输出 | **200/200** |
| 客服话术（强特征） | **0** |
| 复述 prompt 条目 | **0** |
| 数字乱码 | 3（全是「阿0」「8银行18钱」「付款密码601001001」这类数字密集原句 → **误报**） |
| **崩坏合计** | **3/200 = 1.5%（逐条核对全是误报 → 真实崩坏 ≈ 0）** |
| 输出/输入长度比 | 0.878｜术语保留 0.983 |

**HA 意图（自然语言 → Hermes 规则层那条路，手机 chat 端点实测）**：**14/14 = 100%**

→ 对照用户给的判据「1B 达到 HA ≥95%」：**达标**。

### 三、两个新踩的坑

1. **`-sp` 不可用**：`-sp`（special tokens output enabled）能把 CONTROL token 里的
   `<function`/`<param>` 标签打出来，**但会直接把输出打成 `******` 垃圾**
   （Mac b12774 与手机 b12843 都复现）→ 结构化工具调用这条路暂时走不通，
   改走自然语言（模型说「将客厅灯光打开」，Hermes 规则层解析，100%）。
2. **换运行时必须重跑基线**：不能拿旧机器上的数字下结论（本项目已经吃过一次大亏）。

### 四、待办：对话域会污染清洗域

第 5/6 轮把「对话域」（管家 prompt + tools）并进训练后：

- MLX 里模型正常（清洗 prompt 的 top-1 token 就是正确改写的首字）
- **llama.cpp 里清洗域直接退化成 `******`**，对话域却正常

已排除：标签掩码错位（对齐正确）、数据里有复述/带标签样本（没有）、权重溢出 F16（没有）、
q/k 行序（置换/不置换的 out3 在手机上都正常）。
→ **下一步**：二分层训练（清洗域 + 仅工具域，不带知识样本）定位污染源；
  或直接放弃 XML 工具调用形态（Hermes 规则层已 100%）。

---

## §56 v1.3.49：三路审查 + 修复 + 双端装机验证（2026-12-04）

### 一、审查范围与结论

用 ponytail（死代码/无效文件）、UI/UX（三端界面）、开源合规与隐私三路并行审查。
仓库不含历史敏感对象。

### 二、已修（工作树，本版本）

| 类别 | 内容 |
|---|---|
| **隐私** | 全仓无真人称呼、内网 IP、本机路径、密钥；训练语料与权重由 `.gitignore` 挡在库外。 |
| **P0 功能** | `server/start-all.sh` + `keepalive.sh` 的 `$(date +%H)` 未加 `10#`：每天 **08:00–09:59** 必崩（`09: value too great for base`）。实测复现并证明修复。 |
| **P0 UI** | 录音权限被拒后**全程零提示** —— App 看起来正常但一句都不录，无从排查。加了权限闸门页（去授权 / 打开系统设置两条出路）+ `LifecycleResumeEffect` 重查。 |
| **P0 UI** | 分页页码可渲染「3/1」且列表同时谎报「暂无录音片段」（保留期清理让 `totalPages` 变小而 `page` 不变）。读时 `coerceIn` 夹取。 |
| **P0 UI** | 删除声纹角色：28dp 触控 + 点一下直接删。补到 48dp + 二次确认（Mac 端本来就有，两端不一致）。 |
| **对比度** | 三端共 6 组 token 按 WCAG AA 实算重定（Android `TextFaint` 2.28→4.66、Mac 亮色 tertiary 2.88→4.58、Mac 亮色五个强调色 2.75~3.89→4.53~5.18、console 浅色 teal/faint/amber 3.43/3.06/4.41→4.62/4.57/4.82、深色 indigo 4.33→5.11）。提亮后与次级色撞色的，**同步上移次级色保层级**。 |
| **Mac** | 「服务在跑但 API 失败」时错误永不显示（条件写成 `service.status != .running`）；5 个 ≈10pt 图标按钮补到 24pt + `accessibilityLabel`（原来只有 `.help()`，VoiceOver 读不到）。 |
| **文档** | `-sp` 的错误结论在 `start-phone-mc1b.sh`、`docs/verification.md` 两处自相矛盾，统一改成「不可用」；`lora/README.md` 的 `mac_port: 8088` 示例加更正注记（8088 是另一套服务的 nginx，数字人服务是 8766）。 |
| **版本** | `tools/check-version.sh` 把五个文件都跟 `VERSION` 比，与 `bump-version.sh` 文件头的「两条版本线」约定冲突，导致自检**永远 FAIL**。改成应用线两处互比、壳线三处互比、跨线不比。 |
| **删除** | `docs/deployment.md` 逐字节重复的 86 行（§十八 出现两次）；`tools/jni-vad-probe/`、`tools/realdevice/`（零引用）；`lora/prompts/app_clean_v1.txt`、`teacher_prompt_v3.txt`（零引用）。 |

### 三、双端装机验证（实测）

**手机**（红米 25053RT47C，USB 直连）：`versionName=1.3.49`、`versionCode=114`、
`lastUpdateTime=2026-12-04 09:33:49`；`capture_service` + `guard_service` 两个前台服务
`isForeground=true`；采集循环在跑。APK 内已核对含权限闸门文案、删除确认文案与新 `TextFaint` 色值。

**Mac**：`/Applications/数字人服务.app`（壳 1.0.7 / 应用线 1.3.49）重建并安装，自检 10 项通过；
`https://127.0.0.1:8766/api/health` 带 token → **HTTP 200 `{"ok":true}`**；
局域网 `https://<内网IP>:8766/api/health` 可达（401 = 鉴权正常）;
捆绑的 `start-all.sh` / `keepalive.sh` 已是 `10#` 双修版本。

### 四、审查结论里的三条**错误**（已核实，未采纳）

| 审计结论 | 实测 |
|---|---|
| 「两个 icns 重复，删一个省 3MB」 | md5 相同但分属 Tauri 壳与 Swift 应用，是**两个 App 各自的构建输入**，删任一个都会破坏对应 App |
| 「`run-app.sh` / `run-llm.sh` 是过期启动脚本」 | 由 `macapp/Scripts/build.sh` 生成，被 `ServiceManager.swift` 与 `server/app/llm.py` 实际调用 |
| 「`libs.versions.toml` 有 4 条孤儿条目」 | 精确比对（dash→dot）后真孤儿 **0 条** |

### 五、遗留与需决策

1. **唤醒词链**：`大锅` 是内置默认词（不可删除），耦合 `config.py` 词表 + `keywords.txt` 拼音变体 + KWS onnx 模型。
   用户可在设置页追加自定义唤醒词（逗号/换行分隔），追加词走文本层匹配：本机模式在 ASR 转写后判定，
   局域网模式随 `talk/start` 的 `wake_word_aliases` 上报服务端判定。内置词的 KWS 模型不需改动。
2. **手机配对仍是错的**（`mac_ip` 指向手机自己的地址、`mac_port=8088`；正确是 Mac 的局域网 IP + `8766`）。
   手机端只有 `get` 没有写入端点，`run-as` 也被拒（release 包不可调试），**必须解锁手机在设置页改**。
3. **已污染的 LoRA 权重**（`adapter-286.safetensors` + 两个 GGUF）由含真名语料训练，
   即使 JSONL 全删，权重仍可被诱导复述真名 → 应从「可发布产物」清单永久移除。

---

## §57 v1.3.51：技术栈复核 + 评测方法学修复（2026-12-04）

### 一、联网核实的最新技术栈（2026-12-04）

| 项 | 事实 |
|---|---|
| **MiniCPM5-15B-A2.5B** | **2026-12-03（昨天）发布**。15B 总参 / 2.5B 每 token 激活（MoE），512K 上下文，Apache-2.0。官方 36 项均分 64.4；AA Intelligence Index 11（同参数级最高）。iPhone 18 Pro Max 52 tok/s；**LCO 路径 30 tok/s @ 约 3GB 内存**。原生单轮并行工具调用。 |
| **llama.cpp** | 最新**稳定版仍是 v1.1.0（b12774，11-26）**，无 v1.2.0。最新预发布 b12950。brew 与 GitHub tag 一致。 |
| 硬约束 | 15B-A2.5B 要求 **b12847+**；手机实测 `build 12843`、Mac 是 `1.1.0`(b12774) → **两端都跑不了**。 |

### 二、本版**没有**换模型，直说原因

1. **两端运行时都不够**（b12843 / b12774 < b12847），不升级根本加载不了。
2. **换底座必须重训 + 重跑全套验收**，等于推翻第 5 轮训练与全部真机盲测结论。
3. **手机档 1B 没有过时** —— llmreference 在 2026-12-03 的刷新里仍标 `Current`。

到 15B-A2.5B 的 6 步路径（含回滚判据）见 `docs/ARCHITECTURE.md` §4.2。

### 三、评测方法学修复（本版唯一实质改动）

盲测脚本 `tools/training/eval_real_blind.py` 补了四个能力，**App 侧零行为变更**：

| 能力 | 为什么需要 |
|---|---|
| `--dump-jsonl` / `--fixed-jsonl` | 手机 `/api/v1/segments` 是 `ORDER BY startOffsetMs DESC`，采集循环一直在跑，隔几分钟前 200 段就换一批 → A/B 两组不是同一批数据，结论不成立 |
| `--seed` | 只设 `temperature` 时 llama.cpp 每次随机种子 → A/B 同时变了被测参数和种子，差异小无法归因。已实测：本 build 把 `seed: 0` 当**固定**种子（同段同 body 连发两次输出逐字节相同） |
| 断线重试 + `adb -s <serial>` | 原来用裸 `adb forward` + `capture_output=True`，多设备下报 `more than one device/emulator` 被吞掉 → 隧道没重建，重试三次打同一条死隧道。现在显式带 serial（从 `DH_ADB_SERIAL` 取，**不硬编码**）并检查退出码 |
| `--min-p` | 为后续 A/B 预留 |

### 四、踩到的坑（都会让结论失效，已全部修）

1. **连接错误被静默记成「空输出」** → adb 隧道中途断一次，200 段里 193 段变空，
   看起来像「模型崩了」。已补重试 + 显式报错。
2. **单槽会被 App 自动清洗抢**：`llama-server` 实测 `-np 1`（单槽串行），
   `CaptureService.kt:689` 在 `pending >= cleanBatchSize(10)` 时会调 1239 穿插进来。
   跑 A/B 前后都要 `adb logcat | grep CleanBatch` 确认为空。
3. **文档失实**：曾在 `ARCHITECTURE.md` 写「已在 v1.3.51 落地」，而当时版本是 1.3.50、
   §6 表里无对应条目、A/B 未出结论 —— 三处失实。已改为如实口径。

### 五、min_p 的结论：**未验证，App 侧未启用**

llama.cpp 默认 `min_p=0.05` 会滤掉模型打破复读循环所需的低概率 token
（OpenBMB 在 15B-A2.5B 说明里点名，建议关掉）。

**但这条建议针对 15B-A2.5B，不是我们手机上的 1B，而我们的复读率本来就是 0。**
所以 App 侧**保持原样未改**，评测工具已具备验证能力，验证后再单独出版本。

A/B 五条判据（同批 200 段 / 同 seed / A 先到 200/200 / A 对上术语保留 0.983 与崩坏≈0% /
期间无 CleanBatch 污染）写在 `docs/ARCHITECTURE.md` §4.2。

---

## 设置页 UI 一致性 & 说明折叠（2026-12-05，v0.0.6）

### 底色差异：查实为「主视觉卡」设计，不是 bug

像素实测（1280×2772 截图取色）：

| 区域 | 设置页 | 状态页 |
| --- | --- | --- |
| 页背景 | `#0C0F19` | `#0C0F19`（一致） |
| 第一张卡 | `#171D31`（Surface1） | `#20273E`（Surface2） |

状态页首卡是 `GlassCard(elevated = true)` —— 每页一张「主视觉卡」故意提亮；
设置页是配置列表，全部 Surface1。底色本身一致，观感差异来自这个设计。
**结论：不改主卡层级，避免破坏状态页的信息层级。**

### 说明文字过长 → 折叠

新增共用组件 `CollapsibleHint`（`ui/theme/Components.kt`）：默认只显示一行「说明 ▾」，
点开展开正文，再点收起。状态用 `remember` 不持久化 —— 离开设置页再回来自动回到折叠态，
符合「看完就折叠」的预期。

已替换的长说明（7 处）：

| 位置 | 原长度 |
| --- | --- |
| 后台保活 | 70 字 |
| TalkCard · 应答目标 | 150 字 |
| TalkCard · 实时对话模式 | 195 字 |
| TalkCard · 录音时长 | 122 字 |
| TalkCard · 传送范围 | 124 字 |
| 声纹角色 | 131 字 |
| 蓝牙 MAC | 145 字 |

### 去重

「准实时上传」卡里原有一段按 `uploadOnMetered` 分支的说明，与下方
「移动网络下也上传」开关的 description 几乎逐字重复。已删掉分支说明，
只保留开关没有的信息（「此轮只补转写，去口气与总结仍在每日处理时间生成」）。

### 顺手修掉的阻断性 bug：DSH 误判未安装

状态页显示「未安装 DeepSeek Harness Go」，但该 App 实际已安装且进程在跑。
根因：`AndroidManifest.xml` **没有 `<queries>` 声明**，Android 11+ 包可见性限制下
`getLaunchIntentForPackage("io.github.ccch1mneyyy.dsh_app")` 恒返回 null。
已在 manifest 增加：

```xml
<queries>
    <package android:name="io.github.ccch1mneyyy.dsh_app" />
</queries>
```

不修这一条，「唤醒后由谁应答 = DSH」这条路永远是「未安装」。

---

## §58 v0.0.7：三路审查（ponytail / UI-UX / 文档合规）+ 修复（2026-12-06）

### 一、审查方式

三路并行只读审查，各自出报告后**逐条复核**再动手 —— 复核阶段推翻了 4 条结论
（见第五节），避免按错误结论改坏东西。

### 二、开源模式核对（用户明确问的）

**当前是标准 AGPL-3.0**，口径正确且自洽：

- `LICENSE` 是 AGPL-3.0 全文（34,523 字节）
- `README` / `NOTICE` 口径一致：允许商用、修改后必须同样 AGPL 开源、
  **SaaS 也算分发**、不能闭源
- 全仓**零条**自造限制条款（`221f1cc` 已把「禁止二次封装商用」那类移除干净）

**但补了一条边界说明**（README 许可证节）：AGPL 拦不住别人 fork 后改个名字拿去卖 ——
只要他们保持 AGPL 并公开源码，许可证允许。AGPL 保证的是「改了就必须开源」，
不是「别人不能拿它做生意」。想彻底禁商用就得换非自由许可证（那就不是开源了）。
原先 README 没写这条，容易被理解成 AGPL 能禁止商用。

### 三、已修（按风险排序）

| 类别 | 内容 |
|---|---|
| **隐私** | `docs/verification.md` 里的手机 USB 序列号（硬件指纹，无信息价值）→ 删 |
| **NOTICE 失实** | 删掉 `soundfile`（`tts.py` 明确说「没必要引入」，不是依赖）；补上 `mlx-audio`（直接依赖且 `tts.py` 真在用，却漏列） |
| **文档失实 8 项** | `_version.py`「4 个组件」实为 7 处；`lora/README` 版本写死 0.0.1；README 的 AGP 9.4.1 实为 9.5.3；README 写桌面壳用 Vue 而实际无该依赖；`deployment.md` 声称「仓库内」的文件不存在；`server/README` 指向不存在的 docs；`server/README` 两处 mlx 端口 1234 与同文件 1235 矛盾 |
| **真 bug：LLM 端口默认值** | `config.py` 两处裸默认是 `http://127.0.0.1:1234/v1`，而该文件自己的 docstring 写着「LLM 地址从 1235 掉回 1234 → 管线照常跑完，只有干净稿与总结是空的，日志里连一条 warning 都没有」。默认值触发的正是它自己警告的静默丢数据。已改 1235（与 5 处权威值一致） |
| **真 bug：JSON 转义** | `LocalApiServer.jsonString` 手写转义只处理 `\\ " \n \t`，并把 `\r` **直接删掉**（数据丢失）；`\b`/`\f` 等 <0x20 控制字符原样留在字符串里 → **产出非法 JSON**。改用同文件已 import 的 `kotlinx.serialization.JsonPrimitive` |
| **真 bug：has_alias 漏传** | `_ask_hermes` 的 docstring 与 `hermes_client.invoke` 的 docstring 都写明它是「唤醒词命中线索」，设计意图是「两边只要有一边认为在叫它就算在叫它」，但调用处**没传这个参数** → Hermes 永远收到 False。手机端 ASR 命中唤醒词而 Hermes 变体表漏了时，Hermes 判「没在叫我」→ 不回复。已补 |
| **死配置滑块 2 个** | `DH_TTS_MING_IDLE_UNLOAD`（进程内常驻方案 2026-10-22 实测走不通已废弃，代码用硬编码常量）与 `DH_TIMESTAMP_GAP_MIN`（「— HH:MM —」分隔行服务端**从未实现**，零读取点）。两者都挂在设置面板上可调却无效 → 连同 README 两处说明一并删除；`_apply_env()` 实测通过 |
| **安全：Tauri shell 权限** | `capabilities/default.json` 的描述写着「不开 fs/shell/http」，同一文件却授了 `shell:allow-execute` —— 自相矛盾，且前端零引用 shell API。已撤权限 + 删 `tauri-plugin-shell` 依赖与注册，`cargo check` 通过 |
| **冗余资源** | `tray-32.png` 与 `32x32.png` 逐字节相同（md5 `441459b3…`）→ 改配置指向后者并删除 |
| **CI tag 硬编码** | `desktop-build.yml` 触发条件是 `tags: ["desktop-v*"]`，但 `tag_name` 硬编码 `v1.0.0` —— 推 `desktop-v0.0.7` 会去建一个叫 v1.0.0 的 Release。改用 `${{ github.ref_name }}` |
| **SHA256 校验缺失** | README 一直写「还原脚本会校验 SHA256」，脚本实际只做拼接+解码。11 个分片坏一片就会静默产出坏模型并 exit 0。已补校验（基准 `e2d20482…`，先写临时文件、校验通过才改名），正常与失败路径都实测过 |
| **数据说谎** | Mac 概览页「今日人声段」在日终处理前恒为 0 且文案显示「今天还没有采集」—— 根因是 `report_dates()` 用 `FROM report LEFT JOIN uploaded_segment`，只返回**已有 report 行**的日期，而 report 由日终创建。服务端新增不依赖 report 的实时口径 `today_speech_segments()`，Mac 改用之；老服务端无该字段时显示「—」而不是谎报 0 |
| **force 注释失实** | `routes.py` 注释承诺 force=1 会「即使全部段都已转写过也继续重建」，实际 `run_for_date` 收了 `force` 从不读它。**未实现**——那个早退分支上写着实测踩过的坑（绕过会用空内容覆盖已有日报）。本版只把注释改成如实，实现留作单独项 |

### 四、验证方式（每条都有可复现证据）

- 7 个改过的 Python 模块：用**打包 App 的 python** 真 import（`py_compile` 查不出 `NameError`）—— 过程中就抓到一个：给 `console.py` 加 `datetime.now()` 时忘了 import，编译过但运行必崩
- Rust：`cargo check` 通过（37.39s）
- Swift：`swift build -c release` 通过（16.12s）
- Android：`assembleRelease` 通过
- `today_speech_segments` 的 SQL：用同 schema 的内存 SQLite 验过滤条件（is_speech=1 且 text 非空、限定日期），返回数与预期一致
- 还原脚本：正常路径（SHA 匹配）与失败路径（破坏一个分片 → 明确中文报错、退出码 1、不留产物不留临时文件）都实测
- `config._apply_env()`（改 `global`/reload 最容易改坏的地方）实测通过

### 五、复核推翻了 4 条审查结论（未采纳）

| 审查结论 | 实测 |
|---|---|
| 「`speaker_ecapa.onnx` 39.6MB 已入库，与 11 个分片构成 90MB 双份」 | **错**。该文件不在 git 索引里（`did not match any file(s) known to git`），且被 `app/.gitignore:8` 忽略。索引里 speaker 目录只有 50.3MB（11 个分片）。审计者看到磁盘上有文件就当成已入库 |
| 「`libs.versions.toml` 有 4 条孤儿」 | **错**。按 dash→dot 转换后逐条比对，29 个 library + 5 个 plugin alias **孤儿 0 条** |
| 「两个 icns 重复」 | **错**。md5 相同但分属 Tauri 壳与 Swift 应用，是各自的构建输入 |
| 「`run-app.sh` / `run-llm.sh` 是过期脚本」 | **错**。由 `macapp/Scripts/build.sh` 生成，被 `ServiceManager.swift` 与 `server/app/llm.py` 调用 |

### 六、脱敏与训练数据（红线）

- 12 个第三方真人称呼：tracked 文件 **0 命中**
- 内网 IP / 本机绝对路径 / 真实邮箱 / 手机号 / 密钥：**0**
- 入库文件里 `.jsonl` / `.safetensors` / `.gguf` / `.bin` / `.pt` / `.pth` / `.db`：**0 个**
- 未跟踪且未忽略的文件：**0 个**（`git add -A` 不会吸进任何东西）
- `git check-ignore` 实证：`lora/data/`（**全仓唯一含真实人名的目录**）、`lora/releases/`、
  `tools/training/data/`、`server/env.local`、`server/data/`、`app/dh.properties`、
  `macapp/dist/`、`app/app/build/` 全部被挡
- 仓库图片 15 张**全是图标**，无一张界面截图 → 无可删截图

### 七、遗留与待决策

1. **`force=1` 强制重算未实现**（本版只把注释改如实）—— 需先验证绕过早退不会重现「日报被清空」。
2. **`serde` / `serde_json` 零引用但保留** —— 它们是 tauri 传递依赖且显式开了
   `features = ["derive"]`，删直接声明可能让 derive 特性不再启用，要删必须先跑完整 build。
3. **控制台暗色 `--faint` 对比度 3.38–4.04**（需 ≥4.5）—— 全站级别硬伤，未修。
4. **控制台 0 个 ARIA 属性** —— 屏幕阅读器用户等于不可用，未修。
5. **Android 折叠控件 24dp（设置页 9 处）、固定 44dp 按钮群** —— 未修。
6. **三端「语音段」口径不一致**（Android 本机口径 vs Mac 服务端口径）—— 未修。
7. **跨端 token 漂移**：控制台自成第三套色板，缺 `--green`（Android/Mac 用 green 表示成功，控制台用 teal）。
8. **GitHub 远端**：`origin` 本地配置曾误指向不存在的 `simi-daguo`，已修正为 `symi-daguo`；
   远端历史已被重写为干净版本（purge 前对象返回 404、git 报 `not our ref`）。

---

## §59 v0.0.8：把 §58 遗留项全部做掉（2026-12-06）

### 一、对比度（控制台是三端里唯一的硬伤）

| 项 | 改前 | 改后 | 判据 |
|---|---|---|---|
| 暗色 `--faint`（23 张卡标题 / 表头 / 空态文案 / 全部说明段共用） | `#6b7484` 最差 **3.38** | `#8791a2` 最差 **5.01** | WCAG AA ≥4.5 |
| 浅色强调色 teal/amber/red/blue | Pill 底 3.83–4.25 | 4.69–5.15 | 三种用法全部 ≥4.5 |
| 控制台缺 `--green` | 无（用 teal 顶替「成功/就绪」） | 暗 `#4ADE80` / 浅 `#0d6e31` | 与 Android/macOS 同语义同色相 |

浅色强调色是**加深**而非提亮 —— 加深对三种用法（白底作文字 / Pill 底文字 / 白字压它作按钮底）
**全部是净改善**，实算确认。`.dot.on` / `.pill.on` 的「就绪」态从 teal 改 green，
消掉「同一语义在三端两个色相」。

### 二、Android 触控目标（Material 3 ≥48dp）

| 控件 | 改前 | 改后 | 影响面 |
|---|---|---|---|
| `CollapsibleHint` 折叠控件 | **24dp**（padding 4dp + labelMedium 16sp） | 48dp | 设置页 **9 处**共用 |
| 声纹弹窗按钮 | 44dp | 48dp | 7 处 |
| 停止回放 | 36dp | 48dp | 1 处 |
| 播放/停止 | 32dp | 48dp | 1 处 |

`StatRow` 的 `heightIn(min = 36.dp)` **保留** —— 它是纯展示行、不可点，不适用触控判据。

### 三、三个「失败被吞」（用户点了没反馈）

| 位置 | 原来 | 现在 |
|---|---|---|
| 立即处理 | 成功失败都只进 logcat，界面与「什么都没发生」一样 | 显示「已处理 N 段」/「处理失败：…」，4 秒自动清 |
| 日报自动生成失败 | 只进 logcat，页面永远停在「还没有日报」 | 空态区分「还没有日报」与「日报生成失败」（红色） |
| 手动开始被采集时段拦截 | `_windowBlocked` 被写入但**界面从没读过** | 在「开始录音」按钮上方显示原因，5 秒自动清 |

第三条是复核时发现的：**审计建议删掉它**（公开的 `windowBlocked` 零引用），但 `_windowBlocked.value`
在 `AppViewModel.kt:301` 确实被写入 —— 说明这条提示算出来了却从不让用户看见，
和前两条是同一类。删掉会丢掉意图，**接到界面上**才是对的。

### 四、控制台无障碍（改前全站 0 个 aria/role）

- 错误/提示条：`role="status"` + `aria-live="polite"`（WCAG 4.1.3，屏幕阅读器要能播报）
- 页签：`nav role="tablist"` + 8 个按钮 `role="tab"` + `aria-selected`（WCAG 4.1.2）
- 5 个只靠 placeholder 当标签的输入框：补 `aria-label`（WCAG 3.3.2）
- 可点的行业 `<div>`：`role="button"` + `tabindex="0"` + `aria-pressed`，
  **并补 Enter/空格键盘事件** —— 只加 tabindex 能聚焦却不能激活，仍不满足 WCAG 2.1.1

### 五、死代码（24 个零引用符号，逐个实证后删）

Kotlin 16（`StatDao` 3 个零调用查询 + `SegmentDao.observeOfSession` +
`SessionDao.countBetween` + `WavWriter.repair/byteSize` +
`VoiceprintEngine.nextOtherLabel` + `AsrEngine.isBundled` +
`SettingsStore.needsProbe` + `AppViewModel.resetBackup/resetTtsTest` +
`MacClient.playable`）、Python 5（`store.rename_speaker_label` /
`cleanup_talk_messages` / `get_talk_message` / `get_named_speakers_with_embeddings` /
`config.read_industry_text`）、Swift 4（2 个未读的 Decodable 字段 + 2 个未用常量）。

Swift 那 2 个 Decodable 字段服务端仍在发（`token_enabled` / `hotword_max`），
删掉安全 —— Codable 忽略多余键。

删除后 `git grep` 逐个复核：**24 个全部 0 命中**。

### 六、验证（全部实测）

| 层 | 结果 |
|---|---|
| Android `assembleRelease` | BUILD SUCCESSFUL |
| Swift `swift build -c release` | Build complete (13.99s) |
| Rust `cargo check` | 通过（v0.0.7 已验，本轮未动 Rust） |
| 7 个 Python 模块 | 用**打包 App 的 python** 真 import 全过 |
| 手机 0.0.8/120 | 双前台服务在跑、RSS 549MB、**FATAL 0 / AndroidRuntime 0**、本地 API 仍返回合法 JSON |
| Mac 0.0.8 | `/api/health` 200、`state` 含 `today` 字段、RSS 85MB、**0 ERROR/Traceback** |
| 版本自检 | 7 处一致，退出码 0 |

### 七、仍然没做（附理由，不是遗漏）

1. **`force=1` 强制重算** —— `run_for_date` 收了 `force` 从不读它。早退分支上写着
   实测踩过的「日报被清空」坑，让 force 绕过它有把数据丢失放回来的风险。
   **需先验证绕过早退不会重现该坑**，不能顺手改。
2. **`serde` / `serde_json`** —— `src/*.rs` 零引用，但它们是 tauri 传递依赖且显式开了
   `features = ["derive"]`，删直接声明可能让 derive 特性不再启用。**要删必须先跑完整 build**。
3. **三端「语音段」口径不一致** —— Android 用本机口径（`filePath!='' AND durationMs>=2200
   AND status!=DELETED`），Mac 用服务端口径（`uploaded_segment WHERE is_speech=1 AND text!=''`），
   同一天手机显示 12 段、Mac 显示 3 段。**统一到哪个口径是产品决策**，不能替你定。
4. **Mac 135 处 `.font(.system(size:))` 写死** —— 不响应 macOS「辅助功能 → 最小字号」。
   改成语义字体的改动面大（135 处），且要真机验证视觉不跑版。
5. **Android 展开屏 900dp 上限** —— 大屏两侧各留约 150dp。控制台已用 `--page:3200px` +
   `--edge` 解决同一问题，Android 端可照做。

---

## 语料质量劣化诊断（2026-12-09）

用户反馈：「很多都不是我说的话，识别的人也错了，完全词不达意，还不如最早期部署的。」

### 一、清洗模型从 4B 退到 1B（主因）

线上 1239 实际跑的是 `minicpm5-1b-ft-Q4_K_M-v2.gguf`，而最好的版本是
`smarthome-4b-v10-IQ3_XXS.gguf`（早期部署用的就是它）。同一批原文三方实测：

| 原文 | 4B v10（早期） | 1B v4（新） | **1B v2（线上）** |
| --- | --- | --- | --- |
| 你太不专业了，你不可以这样子糊弄我。 | 你太不专业了，不可以这样子糊弄我。 | 你太不专业了，你不可以糊弄我。 | 您过于缺乏专业性，无法如此敷衍地处理我。 |
| 就人专专业一点的去处理，好不好？ | 就人专业一点的去处理，好不好？ | 就人专专业一点的去处理，好不好？ | 专攻相关领域进行处理。 |
| 模板都在我的项目中，我的本地都有两个主题项目… | 模板都在我的项目中，我的本地都有两个主题项目…（原样+句号） | 模板均在项目中，本地有两个主题项目… | 模板均位于我的项目中…用户可获取时间获取方式。 |
| 一定要使用免费开源优秀的技术战项目。 | …技术**栈**项目。（纠正） | …技术战项目。 | …技术项目。（吞字） |

**1B v2 把「你」改成「您」，把「好不好」整句删掉，完全是另一句话** —— 这正是用户说的「不是我说的」。

根因不是 prompt：1B 用的 `clean_strong_v1.txt` 明写「改动幅度要明显」「口语改书面语」，
但**换成保守 prompt 后输出几乎不变** —— 模型本身是按强改写数据训练出来的，
指令遵循也弱（做了对照实验，两种 prompt 输出差异 <5%）。4B 则能同时做到「忠实 + 纠术语」。

**修复**：1239 改起 4B（`/data/local/tmp/smarthome/start_4b_1239.sh`）。
App 按模型名分流：含 minicpm → `/completion` + 强改写 prompt；否则 → `/v1/chat/completions`
+ 保守 `SYSTEM_PROMPT`。起 4B 即自动走保守路径。代价约 7 tok/s（1B 约 20）。

### 二、ASR 错字未被词表覆盖（次因）

SenseVoice int8 没变过（还是早期方案），但它是「技术栈→技术战」「Agent→A整」
「本地→本季」这类同音误写的来源。手机侧靠 `TERM_FIX` 规则表纠正，而原表只有约 30 条
（KNX / Aqara / ESP32 / APK / agent / GitHub / Docker / Mesh），**没有技术战、A整**。
已补：

```kotlin
"技术战" to "技术栈",
"A整" to "agent", "a整" to "agent",
```

### 三、`needsLlm` 让多数段跳过了 LLM

`needsLlm()` 只在「无标点且 >30 字 / 语气词占比 >8% / 短碎片 >5 个」时才走 LLM，
其余只做 `fixTerms` 规则清洗（标记 `rules-only`）。实测这批 35 段里只有少数被判需要 LLM。
**含义**：模型好坏只影响「脏段」，干净段完全靠规则表 —— 所以词表覆盖率比模型选型更关键。

### 四、说话人识别（待处理）

50 段里 `TR` 35 条、`本人` 10 条、`他人` 5 条 —— 声纹在跑，但用户的话多数被判成 `TR`。
这是阈值或 `TR` 角色锚点偏移问题，需要重新注册该角色（30 秒朗读）或调阈值，本轮未改。

---

## 工作台「停在 12-04」根因与 Agent API 调用规范（2026-12-09）

### 一、Agent API 到底怎么调（之前调错的两处）

| 项 | 错误做法 | 正确做法 |
| --- | --- | --- |
| Token | 用 `data/agent.token`（`dhag_…`） | `/api/report/*`、`/api/console/*` 认的是 `env.local` 的 `DH_TOKEN` |
| 字段名 | 读 `raw` / `clean` | 实际是 `raw_transcript` / `clean_transcript` |
| 工作台入口 | 只看 `/api/report/{date}` | macapp（DigitalHumanApp）走 **`/api/console/report/{date}`**，首页走 **`/api/console/state`** |

调错 token 的表现是 `401 {"detail":"bad token"}`；调错字段名的表现是
**HTTP 200 但 raw/clean 长度为 0**，很容易误判成「服务端没数据」——这是本轮踩的坑。

### 二、「停在 12-04」的真实原因：report 有行，segment 没有

`/api/console/state` 的 `days[].speech_segments` 来自
`store.report_dates()`：`FROM report r LEFT JOIN uploaded_segment s ON s.date = r.date`。

只补 report 行、不补 segment 行 → `speech_segments` 恒为 0，
工作台看起来就是「这天没有数据」。实测 12-05/06/07/09 全是 0，today 也是 0。

修复：把段记录补进 `uploaded_segment`（`is_speech=1 AND text<>''` 才算数）：
- 12-07 / 12-09：手机现有真实段（101 / 99 条），`install_key=phone-onyx`
- 12-05 / 12-06：手机端段已被清理（只剩 report 文本），从 `report.raw` 每行
  `[HH:mm] [说话人] 正文` 回填（584 / 204 条），`install_key=report-backfill` 标记来源
- 12-04：Mac 本来就有 483 条真实段，**不能重复回填**（本轮一度插成 966 条，已删掉回填的那批）

修完 `/api/console/state`：12-05=584、12-06=204、12-07=101、12-09=99、today=99。

### 三、发现的真实数据缺口（必须让用户知道）

**手机端 `segment` 表只剩 200 条（12-07、12-09），12-04~12-06 的段记录已被清理。**
`recentPage(limit, offset)` 是无条件 `SELECT * FROM segment`，offset=200 返回 0 ——
不是 API 分页问题，是数据没了。report 表里的正文还在（12-04 有 24753 字），
所以日报能看，但**段级明细（谁说的、原音频）不可恢复**。

### 四、总结的生成能力边界

| 端 | 两万字清洗稿生成总结 | 实测 |
| --- | --- | --- |
| Mac Qwen3.5-4B（mlx） | 可以 | 12-05 生成 1823 字，内容正确；但 `mlx_lm.server` 连续多请求后会自行退出（Remote end closed），需逐天重启 |
| 手机 4B（llama.cpp，7 tok/s） | 不可行 | 19443 字触发后超时，回落成 96 字规则版 |

对策：`/api/v1/report/import` 原本「本机 raw 更长就一律跳过」，
现在**正文仍以本机为准，但导入的 summary 比本机长 40 字以上时允许替换**
（手机 raw/clean 不动，只补总结，保证两端正文一致、总结都不残缺）。

---

## 声纹角色管理（2026-12-09，v0.0.11）

用户反馈：「没法知道 TR 是谁，也没法点那个声音」。根因是注册时只存了 192 维向量，
**wav 留在 cacheDir 随系统回收**，`speaker` 表也没有备注和样本路径——列出名字却听不到、
删了也不知道删掉的是谁。

### 改了什么

| 项 | 改前 | 改后 |
| --- | --- | --- |
| 注册录音 | 只取 embedding，wav 在 cacheDir | 复制到 `filesDir/voiceprints/<名字>_<时间戳>.wav` 长期保存 |
| 表结构 | name / embedding / isOwner / updatedAt | 增加 `note`（备注）、`samplePath`（样本路径）；老库自动 ALTER 补列 |
| 列表 | 只显示名字 + 删除 | 名字 + 备注 + 锚点数 + 「管理」入口（点行进入） |
| 管理弹窗 | 无 | 试听注册样本 / 改名 / 写备注 / 删除 |
| 改名 | 无 | 该人**全部锚点**一起改（否则判定时一半旧名一半新名） |
| 备份 | 无 | `GET /api/v1/voiceprint/backup` → zip（roles.json + 全部 wav） |
| API | status / reset | 新增 roles（含备注/有无样本）、sample/{name}（回放 wav）、backup |

`isOwner` 判定改成**按名字**（`name == "本人"`）：老数据这个字段全是 0，
按字段判断会把机主也显示成普通人。

### 声纹秒数：保持 30 秒

`ENROLL_SECONDS = 30` 未改。依据：3~5 秒的样本对环境变化（距离、姿态、噪声）太敏感，
同一人不同环境相似度会掉到 0.55~0.62（Mac 端实测），而 30 秒固定文本能覆盖足够多的音素，
搭配「一人最多 5 条锚点、判定取最大相似度」的策略，实测误判率可接受。
再长会明显增加注册门槛（要连续朗读），收益递减。弹窗里的固定朗读文本与服务端
`voiceprint.py` 的 `ENROLL_SCRIPT` 逐字一致，两端注册的样本可比。

### 老角色的处理

升级后 `roles` 能列出「本人」「TR」，但两者 `hasSample=false`——它们是旧版注册的，
只有向量没有录音，**听不到、只能删掉重录**。管理弹窗对这种情况会直接说明原因，
不会给一个点了没反应的播放按钮。

### 声纹「删不掉」的真相（2026-12-09，v0.0.12）

用户反馈删不掉 TR。实测 `/voiceprint/roles` 已经只剩「本人」——**数据库早删掉了**，
问题在界面：`deleteSpeaker()` 只调 `refreshSpeakers()`，而列表优先渲染 `roles`，
`roles` 没刷新 → 已删的角色一直显示，用户以为没删掉、反复点。

修：删除后 `refreshSpeakers()` + `refreshRoles()` 都刷，并回一条「已删除 N 条锚点」。

另外补了两个能力：

| 能力 | 说明 |
| --- | --- |
| 并入「本人」 | 管理弹窗里对非本人角色提供。自动聚类把同一个声音拆成两簇时，合并比删掉重录省事，也不丢已积累的锚点（`SpeakerStore.mergeInto`，合并后按 5 条上限裁剪） |
| ALTER 静默 | 老库补 `note`/`samplePath` 列时原来每启动一次就打一条 `duplicate column name` 错误日志；改成先读 `PRAGMA table_info` 再按缺列补，日志归零 |

---

## 手机 ↔ Mac 不同步的完整排查（2026-12-12，v0.0.14）

用户反馈：「手机跟 Mac 没有实时同步，Mac 上部署着项目，手机端没把数据传上去。」

### 三层根因（逐层剥开）

| 层 | 现象 | 根因 |
| --- | --- | --- |
| 1. 配置 | `mac_ip=<手机IP>`、`mac_port=8088` | **<手机IP> 是手机自己的 WiFi IP**（实测 `ip addr wlan0`），Mac 实际是 `<Mac局域网IP>`；8088 是另一套 nginx，数字人服务是 8766。文档 12-09 已记过这个错误，但配置又回退了。 |
| 2. 端点选择 | Worker 日志：`上传跳过：连不上 <中转地址>（外网中转）` | `Endpoints.pick()` 的局域网 TCP probing 失败就切 relay。`Endpoints.cached` 有 60 秒缓存，改完配置立刻触发仍用旧判断；实测等满 60 秒才切回局域网。 |
| 3. 模式 | 用户以为 LOCAL 模式不上传 | 实测**不是**：`WorkScheduler.scheduleAll` 和 `DailyUploadWorker.doWork` 都不看 mode，只看 `checkReachable()`。LOCAL 照样上传。 |

修完配置 + 等缓存过期后，Worker `SUCCESS`，Mac `uploaded_segment` 当日新增 9 段，链路打通。

### 同步交互逻辑（回答「每天定时一次还是怎样」）

**不是单一每日同步，是四层叠加**：

| 触发 | 频率 | 走哪条 | 作用 |
| --- | --- | --- | --- |
| `uploadAfterCapture` | 新段落盘立即（KEEP 去重） | `daily_upload_now` | 说完话约 1 分钟内更新日报 |
| `NAME_INCREMENTAL` 周期 | 默认 15 分钟（可配 15/30/60，弹性窗 5 分钟） | 增量上传 | 兜底：漏掉即时触发的段 |
| `uploadOnReconnect` | GuardService 检测到局域网 TCP 上升沿 | `daily_upload_now` | Mac 关机一夜后开机，立刻补传，不等退避 |
| `NAME`（每日） | `processMinuteOfDay` 指定时刻，24h | 终稿 | 跑 LLM 生成日终总结 |

网络约束：`uploadOnMetered=true → CONNECTED`（WiFi+蜂窝都传），false → UNMETERED（只 WiFi）。
退避 LINEAR 15s（不是默认 EXPONENTIAL 到 5 小时），避免 Mac 关机期间退避悬崖。

### 这次新增

| 能力 | 说明 |
| --- | --- |
| `POST /api/v1/settings` | Agent/ADB 直接改 macIp/macPort/token/上传开关，不再靠 UI 点击 |
| `GET /api/v1/sync/status` | 一次看清 mode、配置、手机 IP、是否误配成自己、生效端点、是否走中转、连通性、待传段数、定时参数 |
| `Endpoints.invalidate()` | 保存设置时清 60 秒缓存，改完立即生效 |
| 误配警告 | 若 `macIp == 手机自身 WiFi IP` 直接返回 warning |

修完实测 status：
```json
{"mode":"LOCAL","configured":"<Mac局域网IP>:8766","phoneIp":"<手机IP>",
 "misconfigured":false,"activeEndpoint":"<Mac局域网IP>:8766","viaRelay":false,
 "reachable":true,"pendingSegments":0,"realtimeUpload":true,"intervalMin":15}
```

## 12-12 补同步与「段到了日报没更新」的真相

用户反馈 Mac 工作台仍停在 9 号。实测：

| 表 | 查到的状态 |
| --- | --- |
| `uploaded_segment` | 已有 12-12 的段（上传链路正常） |
| `report` | 最新只到 12-09（工作台读这张表，所以界面停在 9 号） |

**根因不是上传失败，是服务端处理窗口**：`DH_AGG_WINDOWS=13:00,17:45`，
`DH_AGG_BATCH_MIN=30`。窗口外 `/api/done` 只落库不跑管线（`pipeline.py` 返回 `deferred`），
段存进 `uploaded_segment` 但不会生成/更新 report。手机端 `notifyUploadDone` 拿到
`in_window=false` 就不再等待报告。所以"段同步了、日报没变"是**设计行为**：
等 13:00/17:45 窗口或 17:45 终稿任务跑完才会生成日报。

> 想要"上传即处理"的实时模式：把 `DH_AGG_WINDOWS` 留空且 `DH_AGG_BATCH_MIN=0`
> （见 `config.py:510`）。代价是每次上传都跑 ASR+聚类+LLM，CPU/内存占用高。
> 当前维持两段式窗口（省电），但因此窗口外不会即时看到日报——这是预期。

**本次补齐**（先备份库再操作）：
- `report`：写入 12-10/11/12 的 raw/clean（从手机拉取）；12-12 另接收了手机一次完整同步
- `uploaded_segment`：12-11/12 从手机真实段补 338+262 条；12-10 手机段已被保留期清理，从 report.raw 逐行回填 597 条（`report-backfill` 标记）
- `summary`：12-10/11/12 用本机 Qwen 生成 LLM 总结（7396 / 5969 / 3329 字，各 6 张卡片），替代原来几十字的规则版；生成完同步回手机（12-10/11 因本机 raw 更长按现有规则保留本机正文，只 Mac 侧为增强总结）

**最终验证**（Agent API + sqlite）：
```
console/state days: ...12-10=597段, 12-11=338段, 12-12=313段, today=12-12
console/report: 12-10 raw34472/sum7396/cards6; 12-11 raw30610/sum5969/cards6; 12-12 raw15665/sum3329/cards6
PRAGMA integrity_check = ok
```

## 时间轴显示未来时间（23 点）的根因（2026-12-12）

用户反馈：「现在才 16:18，时间轴怎么显示 23 点」。

### 根因：`start_offset_ms` 两种口径混写

服务端 `pipeline.py:161` 与手机端 `LocalApiServer.segTime()` 都按
**绝对 Unix 毫秒**解释 `start_offset_ms`：`datetime.fromtimestamp(ms/1000)`。

但我之前补段时把字段当成字面意思"当天偏移"写成了 `当天毫秒数`（例如 56549244 = 15:42）。
服务端按绝对毫秒解析 → 1970 年附近 → 格式化出 18/20/23 点等**未来时间**。
实测 12-12 段表里 84 条绝对值、其余全是小值，混写导致时间轴乱跳。

### 修法

1. 备份库后，按 `src_seg_id` 从手机取回绝对时间戳覆盖小值段（12-12 修 541 条）
2. 手机已清理的段（12-09/10 的 report-backfill 段）用「当天 00:00（UTC+8）+ 原偏移」换算成绝对值（12-09=133、12-10=597、12-11=59）
3. 用修正后的段时间重建 09~12 四天的 raw/clean 时间轴；正文保留原内容不变
4. 同步回手机（12-10/11 因本机 raw 更长按其原时间轴保留，实测本来就是对的 9~19、8~18）

### 验证

```
段格式一致性：12-09~12 四天小值段全为 0
时间轴范围：12-09 14~15、12-10 9~19、12-11 13~18、12-12 8~16（当前 16:19，无未来时间）
工作台 report：12-12 338 行 08:xx~16:xx；today=12-12
PRAGMA integrity_check = ok
```

**教训**：`start_offset_ms` 名字有误导性（历史命名），实际存的是绝对毫秒。
任何补段/回填脚本都必须用绝对时间戳，不能用"当天偏移"；写入前先看同表已有值的量级。
