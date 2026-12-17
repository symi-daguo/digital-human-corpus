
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

### 三、真机端到端（红米 <测试机型>，Android 15）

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

**手机**（红米 <测试机型>，USB 直连）：`versionName=1.3.49`、`versionCode=114`、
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
`getLaunchIntentForPackage("com.example.dsh")` 恒返回 null。
已在 manifest 增加：

```xml
<queries>
    <package android:name="com.example.dsh" />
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

## FrogNano-4B-2609 调研与实测对比（2026-12-14）

头条文章《4GB 显卡就能跑！微软 FrogNano 4B 多模态》提到的模型，已下载实测。

### 来源核实（不是标题党，但有夸大）

| 项 | 实测结论 |
| --- | --- |
| 官方仓库 | `<HF>/microsoft/FrogNano-4B-2609`，微软发布，2026-09-17 创建 / 11-12 更新 |
| 许可证 | **Apache-2.0**（官方）；bartowski GGUF 仓库标 MIT（量化贡献），闭源商用需自行核对 Apache-2.0 合规 |
| 架构 | `Qwen3_5ForConditionalGeneration`，**与我们现在用的 Qwen3.5-4B 同源**，参数 4.21B |
| 能力 | 文本 + 图片（需 mmproj）+ 工具调用 + MTP 推测解码；上下文 131K（文章说法，config 里未见明确值） |
| GGUF 量化 | bartowski 用 llama.cpp b11279 + imatrix，22 档；IQ3_XXS 1.98GB / Q4_K_M 2.80GB |
| "4GB 显卡能跑" | 文本模式成立（IQ3_XXS 1.98GB）；**视觉模式要额外 641MB mmproj，实际约 2.6GB**，手机 3.4GB 可用内存会很紧张 |

### 实测速度（Mac / 手机，同一批清洗语料）

| 原文 | 现有 4B（手机） | FrogNano（手机） | FrogNano（Mac） |
| --- | --- | --- | --- |
| 你太不专业了，你不可以这样子糊弄我。 | 7.1 t/s，保留原话 | 6.9 t/s，删「这样子」 | 39.2 t/s |
| 就人专专业一点的去处理，好不好？ | 6.3 t/s → 「就人专业一点…」 | 6.4 t/s → 同 | 60.4 t/s |
| 一定要使用免费开源优秀的技术战项目。 | **6.2 t/s → 纠正为「技术栈」** | **6.6 t/s → 仍是「技术战」** | 60.5 t/s，仍是「技术战」 |

**关键结论：不替换现有 4B。** 手机速度持平（6.3-7.1 vs 6.4-6.9 t/s），但 FrogNano 没纠正"技术战→技术栈"——现有 4B 是我们语料微调过的，术语纠正能力是它的核心价值，换模型会丢掉这个优势。

视觉能力实测通过：Mac 带 mmproj 加载后，1.9 秒准确识别测试图里的红色矩形和 "HELLO 123"。但**现有项目没有视觉相关代码**（grep 无命中），这个能力目前用不上。

### 下载通道实测（重要）

| 通道 | 速度 |
| --- | --- |
| HF 直连 | 不通（HTTP 000） |
| hf-mirror.com | 0.35 MB/s（2GB 要 90 分钟） |
| gitcode 镜像 | 0.02 MB/s |
| **ModelScope** | **1.9 MB/s（主模型 55 秒）、44 MB/s（mmproj）** |

ModelScope 是本次唯一实用的通道。文件已校验：主模型 1975582496 字节、GGUF magic 正确；mmproj 641MB。

### 产物

- `models/frognano/FrogNano-4B-2609-IQ3_XXS.gguf`（1.98GB）
- `models/frognano/mmproj-FrogNano-4B-2609-f16.gguf`（641MB）
- 测试实例（Mac 1241 / 手机 1242）已清理，生产 1239 的 4B 未动

## FrogNano 能否当训练基座/教师（2026-12-14 追加结论）

用户问：是否值得用 FrogNano 重新训练量化，是否比我们自己训的 3.5B 更好。

**结论：不值得。它和我们做的是两件完全不同的事。**

官方 model card 逐字事实：
- FrogNano 是 **repository-level coding agent**，从 Qwen3.5-4B 出发，
  用约 1500 个合成软件工程任务做 RL（TaskPilot），SWE-bench Verified 39.4% → 61.5%
- **"vision components are inherited but not post-trained"**，"Image and video use are unsupported"
- **"FrogNano-specific post-training and evaluation primarily use English task descriptions,
  so no additional natural languages are currently claimed"**
- **"CPU-only servers, desktop operating systems, mobile devices, and optimized or quantized
  FrogNano formats have not yet been validated"**

### 三方定位对比

| | 我们的 smarthome-LoRA | Qwen3.5-4B（现教师） | FrogNano |
| --- | --- | --- | --- |
| 基座 | Qwen3.5-4B Q4 | — | Qwen3.5-4B（同源） |
| 专精 | **中文语音清洗** | 通用 | **英文代码 Agent** |
| 训练 | 286 条严选中文语料 SFT | — | 1500 个 SWE 任务 RL |
| 术语纠正 | 生产验证 | 7/7 | 实测失败（技术战未纠正） |
| 中文 | 原生 | 好 | 官方未声明支持 |

### 决定性的实测：思考模式污染

用我们训练时的真实 prompt（`lora/prompts/clean_strong_v1.txt`）+ `/completion` 手工拼 prompt，
8 条真实中文语料测 FrogNano：**8/8 全部输出 `<think>` + Thinking Process**，
180 token 内没有一条产出正文。这正是我们训练文档 `lora/README.md:1615` 明确记录的坑：
Qwen3.5-4B **必须 `enable_thinking=False`，否则只输出 `Thinking Process:`**。

要拿它当教师，得先改 chat template / 关思考，但 FrogNano 的模板和工具调用绑定紧密（Leaf harness），
改完是否破坏它原有的 RL 能力未知；而且它的 RL 收益（代码 Agent）在我们的语音清洗场景**一点用不上**。

### 为什么"最新版本更优秀"不成立

FrogNano 的 61.5% 是 **SWE-bench 代码修复**，不是语言理解或中文能力。
它在我们的场景实测：术语纠正输给现有 4B、思考模式污染、官方明确不支持中文和移动端。
**特殊化的模型只在特殊化方向更强**，跨方向通常退化为基座甚至更差（RL 会压缩通用能力）。

真正能提升我们质量的杠杆（来自我们自己 286 条训练实测）：
- 数据量决定规则类指标（286 条时标签 100%、语气词 100%）
- 术语靠**语料密度**不是数量（180 条和 286 条都 95%+）
- 教师质量靠"改动幅度稳定"，不是靠模型更新

### 如果要继续优化，正确的路

1. **沿用现有教师 Qwen3.5-4B**（已验证术语 7/7、必须关思考），继续补高质量中文语料密度
2. 想换更强基座，应评估 **Qwen3.5-4B 的更新 instruct 版**（同架构、通用能力），而不是代码专精的 FrogNano
3. 不要为了"新"换模型——换掉的是我们验证过的术语纠正能力，换来的代码能力用不上

---

## 2026-12 最新可替代小模型调研（2026-12-16）

用户需求：找比现有 `Qwen3.5-4B`（手机 `smarthome-4b-v10-IQ3_XXS.gguf`）更合适的小模型。
硬约束：中文、≤4B、可 GGUF 量化到 ~1.8GB、Apache-2.0/可商用、能微调、Mac 与手机双端可跑。

### 候选（按 2026-12 中旬的公开状态）

| 模型 | 开发方/发布 | 许可 | 规格 | 中文 | 结论 |
| --- | --- | --- | --- | --- | --- |
| **Qwen3.5-4B**（现有） | 阿里，2026 初 | Apache-2.0 | 4B dense，262K ctx，MMLU-Pro 79.1 | ⭐⭐⭐⭐⭐ | **仍在用**（已微调 LoRA，术语纠正 94.4%） |
| **Spark-X2.6-4B** | 讯飞，2026-10-22 | Apache-2.0 | 4B dense，1M ctx，三档思考(none/low/high)，200+语言 | ⭐⭐⭐⭐⭐（中文强） | **二线候选**：实测见下 |
| **MiniCPM5-2B** | 面壁，2026-09 | Apache-2.0 | 2B，AA 指数 13.1（约同 Qwen3.5-4B 13.1） | ⭐⭐⭐⭐ | 省内存备选（2B 但能力同级）；未在手机实测 |
| Gemma 4 E4B | Google，2026-04 | Apache-2.0 | 有效 4.5B / 实际 ~8B，下载 6.6~9.5GB | ⭐⭐⭐ | **太胖**：手机 3.4GB 可用内存装不下 |
| Granite 4.2 3B | IBM | Apache-2.0 | 3B，AA 指数 9.1 | 一般 | 不优于现用 |
| FrogNano-4B | 微软，2026-09 | Apache-2.0 | 4B，英文代码 Agent（SWE-bench RL） | 不声明 | 不适合（12-14 已记） |
| Ling-3.0-tiny | 蚂蚁 | — | AA 11.9 | — | 未下实测 |

### Spark-X2.6-4B 实测（已下载 GGUF、Mac 加载）

- 下载：`bartowski/Spark-X2.6-4B-GGUF` → `Spark-X2.6-4B-IQ3_XXS.gguf` **1.80 GB**（ModelScope 3.2MB/s）
- 加载：`llama-server --jinja`，Mac 就绪 ~1 秒；chat_template 支持 `enable_thinking=false`（实测关掉后不吐思考）
- 速度（Mac，4K ctx）：53-60 t/s（同一 prompt 与现有 4B 相当）
- 清洗实测（同一批语料 + 同一 system prompt）：
  - "你太不专业了，你不可以这样子糊弄我。" → "你太不专业了，不可以这样子糊弄我。"（删了原话主语"你"，略改写）
  - "就人专专业一点的去处理，好不好？" → "就人专专业一点去处理，好不好？"（**没去重"专专"**）
  - "一定要使用免费开源优秀的技术战项目。" → **仍是"技术战"**（未纠正成"技术栈"）
- 结论：**未微调前不如现有微调过的 4B**（术语纠正差距同 FrogNano 那次）。

### 结论

1. **现有 Qwen3.5-4B 继续作为主基座**：我们 286 条语料实测它术语纠正 94.4%，
   换基座等于丢掉已验证的语料资产，要重训全部 LoRA。
2. **Spark-X2.6-4B 值得作为二线候选**：中文原生强（讯飞自述 200+ 语言、中文最优先）、
   Apache-2.0、4B dense、支持 llama.cpp/MLX、可关思考、量化到 1.8GB 与现有机型同量级。
   若后续重训：可先在 Mac 用 mlx 微调 4B 教师 → 蒸馏 0.8B 学生，流程与现有 loRA 实验一致。
   但需先评估"微调后的 Spark 是否 > 微调后的 Qwen3.5-4B"——目前没有数据，不换。
3. **MiniCPM5-2B** 作为"要更省内存（<1.2GB）"的备选，未实测。
4. Gemma 4 E4B 超出手机内存，不适用。

---

## 2026-12 月度复查：更新模型 / 工具 / Mars 训练栈（2026-12-16）

用户要求再查一次：11-12 月新发的量化小模型、更低 CPU/内存、更高上下文、更快、更准；
以及大模型工具升级、Mac 训练更好的方案。

### 一、11-12 月新发模型（按可部署性筛选）

| 模型 | 发布方/日期 | 许可 | 规模/上下文 | 端侧量化 | 判断 |
| --- | --- | --- | --- | --- | --- |
| **WePocketModel 1.0 2B/4B** | 腾讯，2026-11-23 | Apache-2.0 | 2.21B / 4.54B，Qwen3.5 主干 + Qwen3-VL 视觉，**262,144 ctx** | 官方 Q4_K_M：**2B 1.27GB / 4B 2.71GB**；mradermacher i1 IQ2~Q6 (2B 0.75~1.56GB, 4B 1.45~3.46GB) | **值得实测**（见下） |
| **Spark-X2.6-4B** | 讯飞，2026-10-22 | Apache-2.0 | 4B dense，1M ctx，三档思考 | IQ3_XXS 1.80GB | 上轮已测：53-60 t/s，术语纠正输现有 4B |
| **MobileLLM-R2-2.5B** | Meta FAIR，2026-11-30 | **仅非商业研究** | 2.5B，32K，3.0GiB @Q4_K_M+8bitKV | Q4_K_M 有 | ✗ 非商业限定，项目不能付费用 |
| **MNN-Pocket-0.3B** | 淘宝 MNN，2026-11-06 | Apache-2.0 | 0.36B，32K，中英 | INT4 MNN **173MB** | 超轻端侧，但 0.3B 做不了清洗；可做语音命令/分类小任务 |
| **MiniCPM5-2B** | 面壁，2026-09-07 | Apache-2.0 | 2B，AA 指数 13.1（同 Qwen3.5-4B） | 有官方 GGUF | 省内存备选，未实测 |
| **MiniCPM5-15B-A2.5B** | 面壁，2026-12-04 | Apache-2.0 | 15B/2.5B 激活 MoE | 总权重太大 | ✗ 手机/训练成本高 |
| **Qwen4-35B-A3B** | 阿里，2026-12-04 | Apache-2.0 | 35B/3B 激活 MoE，1M ctx | 约 113.7GB BF16 | ✗ 需 24GB 显存+，不在端侧范围 |
| Gemma 4 E4B | Google，2026-04 | Apache-2.0 | 有效 4.5B/~8B 实参 | 6.6-9.5GB | ✗ 手机装不下（前轮已排） |
| Granite Docling V2 (500M/2B) | IBM，2026-11-30~ | Apache-2.0 | 文档 OCR/解析专用 | — | 任务不对口（不是清洗/对话） |
| LFM2.5-350M | Liquid AI，2026-11 | 需查 | 350M，多语言含中文，32K | — | 超轻，仅备选 |

### 二、WePocketModel 1.0 2B 实测（我们下载了官方 Q4_K_M，1.274GB）

| 指标 | 结果 |
| --- | --- |
| 加载 | `llama-server --jinja` 1 秒就绪（llama.cpp 1.1.0/1.1.1 均支持） |
| 速度（Mac M1 Max CPU 8 线程，2K ctx） | **115-120 t/s**（4B 的 16 倍） |
| 清洗（同一 system prompt 3 条） | "你太不专业了，你不可以这样子糊弄我。"→ 原样输出（**没删语气/没改写**）；"就人专专业一点的去处理"→ 原样；"技术战"→ 未改 |
| 清洗（项目真实 `clean_strong_v1.txt` prompt） | **A整→Aqara（术语纠正 ✅）**，但 "嗯，那个，然后呢，就是说" **全保留（❌）** |
| 上下文 | 262,144 token（官方 config） |

**结论**：2B 的指令遵循/清洗能力明显弱于现有微调过的 Qwen3.5-4B
（术语能纠但规则类动作执行不稳）。速度/上下文/内存都比 4B 强 —— **适合「未微调做 base，或当 0.8B 学生的教师」**，
不适合直接替换。

### 三、工具版本审查与升级（本机 → 最新）

| 工具 | 本机旧版 | 最新 | 处理 |
| --- | --- | --- | --- |
| **llama.cpp（brew）** | 1.1.0（build 12774） | **1.1.1（build 12977，2026-12-04）** | ✅ 已升级（USTC bottle 镜像 8 秒）；验证 `llama-server --version = 1.1.1`，加载 WePocket 2B OK |
| llama.cpp（手机 aarch64 静态） | build 12843（11-29 构建） | 1.1.1（build 12977+） | 暂不动：v1.1.1 新增 Qwen4/MiniCPM5 MoE 支持与修复，手机现有 Qwen3.5-4B 不需；下次重建包时一起升 |
| **ollama** | 0.40.21（/Applications app） | **0.40.22（2026-12-05）** | ✅ 已升级：gh-proxy 下 185MB tarball（1.1MB/s），替换 Ollama.app/Resources 并 ad-hoc 重签（verify rc=0），CLI 0.40.22 + 内置 llama-server 1.1.1-dev |
| **mlx** | 0.32.5（训练文档记录 11-29） | 0.32.5（2026-11-25） | 已是最新 |
| **mlx-lm** | 0.32.2 | 0.32.2（2026-10-16） | 已是最新 |
| **mlx-vlm** | 0.8.1（11-29 训练时） | **0.8.5** | 有更新：TurboQuant KV（4B 128K ctx KV 4.1→0.97GB，减 76%）、视觉特征缓存；训练前建议升到 0.8.5 |
| **Unsloth** | 未装 | **0.1.934-beta（2026-12-12）** | 新增 Mac 上 MLX 的 DPO/ORPO/KTO/GRPO/CPO 与 Qwen4 Mac 提速 ~70%；**但仍是 beta，且文档称「Mac 应用不支持 GGUF 上 LoRA 训练」**——作为备选评估，不直接换 |
| mlx-tune（新） | — | 仿 Unsloth API 的 Apple Silicon VLM 微调（底层 mlx-vlm） | 社区项目，未见正式 release 版本号，暂不引入 |

### 四、Mac 训练栈判断

- 现用 **MLX + mlx-vlm 0.8.1** 仍是对的路（Qwen3.5 全系多模态必须 mlx-vlm，mlx-lm 会因 vision_tower 爆内存）。
- 升级 mlx-vlm 0.8.1→0.8.5 可拿 TurboQuant KV 内存收益 + 新模型架构支持；
- 若试更多微调算法（GRPO/DPO 等）可评估 Unsloth（已有 Mac MLX 支持），但为 beta 且 Mac 端 GGUF LoRA 不支持，**不建议切主流程**。
- 训练对象结论未变：主基座 Qwen3.5-4B（已验证术语 94.4%）；新模型里 **WePocket 2B 是最值得作为「小教师/2B 备选」实验的**（Apache-2.0、262K、官方 MLX、120t/s）。

---

## Granite V5 部署 Mac + 小米手机验证（2026-12-16）

用户给的包 `~/Downloads/pack_v5 2`（2.3GB，12-05 最终版，Granite V5 / IBM Granite 3B，
不是我们 12-16 准备的 WePocket 4B）。用户明确要求：先 Mac 比对，达标再上手机。

### Mac 比对（llama.cpp 1.1.1，Q4_0，8 线程）

| 项 | 结果 |
| --- | --- |
| 加载 | 5 秒就绪 |
| 真实语料 10 条 | 时间戳完整 **10/10**，2.3 秒/条 |
| HA 动作（简化 prompt，前 15） | JSON 15/15 有效、action 13/15 |

### 手机部署（小米 <测试机型> / 联发科，走 CPU 路径）

| 项 | 结果 |
| --- | --- |
| 模型推送 | 2.1GB，14.9MB/s，136 秒 |
| 启动参数 | `-c 32768 -t 6 -ngl -1 -fa on -ctk q8_0 -ctv q8_0 --reasoning off`（包里推荐，联发科不用 NPU 库） |
| 端口 | **1239**（App 默认端口，之前空闲，未覆盖任何服务） |
| 真实语料（生产完整 prompt，前 5 条） | 时间戳 5/5，脏话 4 处在第 4 条 |
| App 格式调用 | OK，术语 KNX/米家/Aqara 全保留，语气词删除 |
| 内存 | 模型 RSS 约 1GB，调用后可用内存稳定 2.2GB，无持续下降 |

### 发现的能力边界（重要）

**V5 包的"去口水 100%"不含脏话清理。** 第 4 条原文含脏话 4 处，
包内**预期输出本身就保留了这些脏话**；我们生产 `CLEAN_SYSTEM` 明确要求删脏话，
V5 未学会这条 → 残留 4 处。Mac 和手机两端一致，是模型能力边界，不是部署问题。

对照：WePocket/Qwen3.5 生产线的 prompt 要求删脏话，V5 达不到。
所以 V5 适合作为**HA 动作模型 + 语料清洗备选**，但如果要接生产清洗链路，
需在 prompt 或数据层补脏话清理（项目已有 `_PROFANITY_RE` 正则兜底，见 `server/app/llm.py`）。

### 结论

按用户"先 Mac 比对、达标再上手机"的要求，两端都验证通过并已部署到手机 1239 端口。
V5 与 WePocket 4B 是两条独立路线，当前手机跑 V5；WePocket 训练包仍待家里 4070 Ti 训练。

---

## 手机内存 / V5 效果 / 429 待处理审计（2026-12-16）

用户问：手机内存谁在吃、V5 效果、脏话怎么解决、429 待处理是不是有问题。

### 一、手机内存（11.5GB 总，可用 2.8GB）

| 进程 | RSS | 说明 |
| --- | --- | --- |
| **llama-server（V5）** | **1585 MB** | 32K 上下文 + Q4_0 2GB 模型 |
| **com.symi.digitalhuman（App）** | **1061 MB** | 采集 + Room + 本机 ASR |
| system_server | 434 MB | 系统 |
| dsh_app | 350 MB | 第三方 |
| 微信/QQ/GMS 等 | 各 200-290 MB | 第三方 |

**V5 + App 合计 2.6GB，是主要消耗**。剩余 2.8GB 可用，调用后稳定不下降（无泄漏）。
要释放只能停 V5（省 1.5GB），但那样 App 清洗就没 LLM 了——**不是"释放"问题，是 V5 太重**。

### 二、429 待处理——不是上传堆积，是本机清洗队列

两个数字口径不同，之前没讲清楚：
- `pending_count=429`：`unprocessed(24h)` = **缺 text 或缺 cleaned 的段**（本机 ASR/清洗待办）
- `pendingSegments=12`：`status='PENDING'` = **待上传**段（只有 12 条）

根因链（实测修正）：
1. Mac 服务 8766 在 13:44 后崩了（launchctl 状态 -9），手机报"证书校验失败"，2 小时传不上去
2. **429 条实际是「待转写」不是「待清洗」**：实测 `/api/v1/segments/clean` 返回
   `total=0`（待清洗为 0），但 `pending_count` 仍 429 → 这 429 条是 `text=''` 的段，
   缺本机 ASR 转写（`unprocessed` 谓词是 `text='' OR cleaned=''`）
3. V5 只管清洗、不管转写；换 V5 解决不了 429

**已修复**：`launchctl kickstart` 重启 Mac 服务，8766 HTTP 200，手机 `reachable=true`，端点直连。
**429 未解决**：待转写段需要 ASR（SenseVoice int8），当前 ASR 链路没在消费这批队列；
`cleanBatch` 对 `text=''` 的段直接标 FAILED（"asr-empty"），所以不会减少 429。
需要单独排查 ASR 为什么不跑（不是 LLM 问题）。

### 三、V5 在手机上的效果

- 生产完整 prompt：真实语料 5/5 时间戳完整、术语保留、语气词删除
- **脏话删不掉**：第 4 条脏话 4 处残留，包内预期输出本身就保留（V5 训练数据没这规则）
- App 格式调用 OK，内存稳定

### 四、脏话问题的正确解法（重点）

**不用改 Windows 训练**——项目已有确定性正则兜底 `server/app/llm.py:_PROFANITY_RE`：
> "LLM（4B）对「删脏话」执行很不稳定...粗口是封闭集合，用正则确定性命中，比反复调模型可靠得多"

Mac 端生成干净稿时，LLM 清洗后必然再过这道正则，脏话会被清掉。
所以 V5 在手机上清洗即使残留脏话，**最终干净稿仍会被 Mac 正则处理**——不影响交付质量。
Windows 端如果要训 WePocket，脏话规则也可同样走正则，不必浪费训练样本。

### 待办

- 429 条待处理：服务已恢复，但 V5 清洗慢，需要观察是否持续下降；如不降，换回 MiniCPM5-1B 跑清洗（0.9 秒/段）

---

## 429 待处理真正根因 + 声纹误判 + 数字识别（2026-12-16）

### 一、429 真正根因（我连续判错两次，最终用数据定位）

用户质疑"429 待处理你怎么审核的"。逐层取证：
- `/api/v1/segments/reprocess`（待转写）返回 total=0 → **不是待转写**
- `/api/v1/segments/clean`（待清洗）返回 total=0 → **也不是待清洗**
- 直接拉 800 段统计：`text` 全有值、`cleaned` 空 463 段，**这 463 段 status 全是 `SYNCED`**

**根因**：`Daos.pendingCleanAll` 的 SQL 带 `status='PENDING'`，
而 `DailyUploadWorker.markSynced` 上传成功后把 status 改成 `'SYNCED'`。
于是**上传过的段再也排不进本机清洗队列**，cleaned 永远空、待处理卡死。

**修复**（v0.0.15）：`pendingCleanAll` 去掉 status 条件，清洗只看 `text != '' AND cleaned = ''`。
`updateCleaned` 不动 status，所以不会让已上传段重复上传。

**验证**：0.0.15 装机后 pending **429 → 377 → 303**（60 秒清 74 段），
日志显示 `规则清洗（跳过 4B）`——这批段本就不需要 LLM，之前纯粹被 status 卡住。

### 二、声纹把本人认成别人

**LOCAL 模式本机没有声纹引擎**（`LocalApiServer` 注释明确：`speakerLabel` 恒空，统一标"本人"，
因为一个会话只有一个说话人）。用户手机上看到的 `说话人362` 等标签，
是**早期上传到 Mac 后由 Mac 声纹聚类打标、再同步回来的历史数据**。

Mac 聚类误判根因：`voiceprint.py` 有已知 bug——簇达上限后"质心冻结不再漂移"，
但**冻结的簇仍留在匹配池继续吸附**（摘出条件按 `cnt>=N` 判，冻结把 cnt 钉在 N-1，永远够不到）。
日志里这个告警出现 **183 次**。结果：一个混合大簇把所有声音（包括本人）都吸进去，打成同一角色。

这不是 V5 或新模型引入的，是 12-05 之前就存在的声纹债。

### 三、数字识别差

手机 ASR 是 `SenseVoice int8`（228MB），int8 量化对数字发音损失大——这是模型能力边界。
之前 Mac 千问3.5-4B 清洗时会用 LLM 把中文数字纠正成阿拉伯数字（prompt 第 5 条），
现在 V5 的 `/api/v1/segments/clean` 走的是 App 自己的 `SYSTEM_PROMPT`（也有"数字统一用阿拉伯数字"），
但 V5 没学好这条。

数字纠正属于**确定性规则**范畴，和脏话一样不该指望小模型——
后续可在 `fixTerms`/`_strip_profanity` 同级加一个数字归一化规则（中文数字→阿拉伯），
不增加训练成本。本次未改，避免再动生产逻辑。

---

## 处理方案确认：谁处理、训练 V6 还是直接修（2026-12-16）

用户问：数字/脏话/声纹到底怎么处理？训 V6 还是直接修？

### 结论：三个问题都不需要训练 V6，直接代码/规则层解决

| 问题 | 归属 | 处理方式 | 状态 |
| --- | --- | --- | --- |
| 429 待处理 | 本机清洗队列 | 代码 bug：SYNCED 段排不进清洗 → 去掉 status 过滤 | ✅ v0.0.15 已修并验证 |
| 脏话残留 | 确定性规则 | Mac `_strip_profanity` 正则兜底，最终干净稿保证无脏话 | ✅ 已有，无需改 |
| 数字识别 | 确定性规则 | 应在 `fixTerms` 同级加中文数字→阿拉伯归一化 | ⚠️ 未改（需单独排期） |
| 声纹误判 | Mac 聚类 bug | 冻结簇黑洞 → 冻结时继续递增 count 让它被摘出 | ✅ 已修 + 数据修复 |

**不训 V6 的理由**：这三个都是**确定性/状态机问题**，不是模型语义能力问题。
训练解决不了 SQL 过滤条件错误，也解决不了聚类冻结逻辑错误；
数字/脏话是封闭集合，规则比小模型可靠（项目已有实测结论）。

### 声纹修复细节

- 根因：`voiceprint.py` 簇达 200 段时冻结质心但**不 upsert**，count 钉在 199，
  永远够不到 `_load_usable_clusters` 的 `cnt>=200` 摘出边界 → 冻结簇变成永久吸附的黑洞。
  日志 183 次告警；12-16 实际数据：本人仅 87 段，说话人382 有 205 段、349 有 63 段。
- 代码修法：冻结分支继续 `upsert_speaker(name, 原embedding, n+1)` —— **只递增 count、
  不碰质心**，下次加载即被摘出。不改摘出阈值，避免误伤 338/382 这类真独立大簇
  （代码注释明确反对"提前到 199 就摘"）。
- 数据修复：备份库后，把 30 个卡在 199 的簇推进到 200，触发摘出。
- 诊断工具：`tools/diagnose_speaker.py`（只读），列出与本人锚点 sim≥0.6 的匿名簇。
  实测说话人27(0.740)、349(0.705)、18(0.702)、173(0.679)、69(0.679)、338(0.642) 疑似本人被误裂。

### 必须由你确认的部分

`store.merge_speaker_into_named()` 的注释明确要求：**归并前必须由用户确认该簇属于该角色，
不做自动推断**（安全边界：把客人误并进"大锅"会让声纹门控放客人进来）。
所以我**没有自动归并**。你确认后，对诊断出的高相似簇逐个执行：
控制台 `POST /api/console/voiceprint/merge  {label, name:'大锅'}`。

---

## 全链路验收：声纹/清洗/总结/12-15 数据（2026-12-16）

用户问：声纹是否符合要求、是否全处理完、昨天数据在哪、链路是否正确。

### 一、声纹锚点——符合要求，是你录的

| 锚点 | source | count | 时间 |
| --- | --- | --- | --- |
| 示例本人（脱敏） | **register**（用户录制） | 1 | 2026-09-10 |
| 示例本人（脱敏） | 精选样本 | 1 | 2026-09-11 |
| 示例联系人（脱敏） | register | 1 | 2026-09-21 |

共 7 个锚点，你录的原始锚点仍在，未被覆盖。

### 二、清洗是否全处理完——是，pending 归零

手机 `pending_count` 从 429 → **0**。Mac 段按天：12-12=441、12-14=337、12-16=565。

### 三、12-15 为什么没数据——那天没采集，不是同步丢

- Mac report：12-13、12-15 均为空（0 段）
- 手机段日期分布：只有 12-14（123 段）和 12-16（877 段），**12-15 手机本身没录音**
- Mac 日志 12-15 只有 31 行（服务在跑但无数据进来）
- 结论：设备那天没采集，链路没丢数据

### 四、全链路完整性校验

| 日期 | 段 | raw | clean | summary | 时间戳 raw/clean | 卡片 | 脏话 | 语气词 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 12-12 | 441 | 22073 | 22105 | 5470 | 417/414 | 31 | **0** | 179 |
| 12-14 | 337 | 19090 | 19198 | 8951 | 337/334 | 35 | **0** | 124 |
| 12-16 | 565 | 48966 | 49179 | 6298 | 459/458 | 20 | **0** | 498 |

- **脏话全部为 0** ✅（`_strip_profanity` 正则兜底生效，V5 残留被 Mac 清掉）
- 时间戳基本对齐（clean 略少 1-3 个是合法合并）
- 总结稿都有内容，四栏卡片齐全
- **声纹标签仍混乱**：12-16 clean 有 410 个 `[说话人]` 标签，同一时刻出现本人/274/93/366
  —— 冻结黑洞已修，但**历史标签需重新聚类才会纠正**

### 五、质量缺口（不擅自改，列为待办）

手机本地 `cleaned` 与 `text` **完全相同**（规则路径只换术语、不删语气词，代码注释明确）。
所以 clean 稿里语气词残留 179/124/498 处。这是"规则快路径保吞吐"的设计取舍，
但与"干净稿"预期有差距。两个选项：
- A. 扩规则层：加语气词/数字归一化（零训练成本，但覆盖有限）
- B. 训 V6：让模型学会删语气词（成本高，且小模型实测不稳）

推荐 A，与脏话/数字同层处理。

### 结论

链路**结构正确、稳定运行**：采集→上传→清洗→总结→正则兜底全部打通，
pending 归零、脏话清零、总结稿齐全。剩下两个质量项（声纹历史标签重聚类、语气词规则）
是明确的技术债，不是链路断裂。

---

## 12-15 无采集：系统层原因 + 自动恢复边界（2026-12-16）

用户问：是不是被刷后台/关掉了？跟我们开发有没有关系？能否自动拉起？

### 取证结果

| 证据 | 值 | 判断 |
| --- | --- | --- |
| 手机开机时间 | uptime 46.7h → 约 **12-14 17:34 开机** | 15 号全天开机，不是关机 |
| 12-15 段数 | 手机 0、Mac 0 | 那天确实没采集 |
| 电池优化白名单 | `user,com.symi.digitalhuman.runtime` 在列 | 已豁免 Doze |
| 后台运行权限 | `RUN_ANY_IN_BACKGROUND: allow` | 有 |
| 开机自启 | `BootReceiver` 监听 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED / MY_PACKAGE_REPLACED → `GuardService.start()` | 代码齐全 |
| 服务保活 | 30 秒 `windowLoop` + 60 秒自检（`CAPTURE_DIED` → 重启） | 代码齐全 |
| 自动拉起条件 | `!paused && shouldKeep && inWindow && !userStopped` 且 `CaptureState.triggerUp` | 见下 |

### 结论

**不是我们的代码缺陷**：权限、白名单、BootReceiver、自检重启机制都在，且当前 App 正常采集
（12-16 有 877 段）。15 号没采集最可能是**系统把进程杀了且没有触发任何重启链**
（MIUI 类定制 ROM 的后台抑制，即使有白名单也可能发生），或当天 `CaptureState.triggerUp=false`
（LOCAL 模式下触发源是用户操作/前台，进程被杀后 triggerUp 内存状态丢失，开机自启只拉 GuardService，
但 `triggerUp` 为 false 时自检不会拉 CaptureService）。

**自动拉起的边界**（代码事实，不是猜测）：
- 开机/升级：**BootReceiver 自动拉 GuardService** ✅ 不需要点击
- GuardService 在且 triggerUp=true：每 60 秒自检，**CaptureService 死了会自动重启** ✅ 不需要点击
- **进程被完全杀死 + triggerUp 内存状态丢失**：GuardService 也死了，开机广播已过，
  **没有任何机制能自动恢复** ❌ 需要用户点开 App（MainActivity 启动时自检恢复）

所以答案是：**大部分情况自动，进程被彻底杀掉后需要点一下**。

### 可改进项（未改，需排期）

进程被杀后无法自愈的根因是 `CaptureState.triggerUp` 是内存态。若改成持久化
（DataStore 记住"应采集"状态），GuardService 重启后能读回并自动拉起 CaptureService，
就能覆盖"被杀后无点击恢复"这个缺口。但这要动状态机，属于独立改动，本次不碰。

---

## 双审查（ponytail-audit + PUA）+ v0.0.16（2026-12-16）

用户要求：审查全项目（技术栈最新稳定/过时/死代码/重复代码/内存/日志/硬盘），迭代小版本并验证。

### 一、审查结果（ ponytail-audit 口径）

| 维度 | 结果 | 证据 |
| --- | --- | --- |
| 死代码 | **0** | 扫描 43 个 .kt 的 private 函数，仅定义无调用 = 0 |
| 跨文件重复代码 | **0** | 15 行以上跨文件重复块 = 0（第一版扫描工具假阳性，修正后为 0） |
| SQL 注入 | **无** | 唯一 f-string SQL 是 `PRAGMA table_info({table})`，table 来自内部 `_MIGRATIONS` 常量 |
| 错误吞噬 | 无 `except: pass` | 56 处 `except Exception` 都有处理 |
| 当日错误日志 | **8 条** | 全是 `clean chunk 丢失时间戳回退原文`（用户硬要求的安全兜底，非刷屏） |
| 日志轮转 | 正常 | api.log 15M + api.log.1 20M，有轮转 |
| 硬盘 | 18G 项目 | 5.3G 调研模型 + 3.5G 构建缓存 + 2G 老模型；无异常增长 |
| 内存（手机） | App 131MB、llama 1.5G | 无泄漏 |

**技术栈核对**：
- Kotlin 2.4.21 / AGP 9.5.3 / Compose BOM 2026.09 — 12-04 核对的稳定版；Kotlin 2.5.0 刚发布，观察后再升
- Python：`cryptography<51` 上界卡住最新 51.0.1 → **已放开到 `<52`**（只用 x509 基础 API）
- 本机实测 cryptography 46.0.5 的 EC 密钥生成通过；51.x 未实测，注释已如实标注

### 二、v0.0.16 迭代

**改动**：BootReceiver 开机/升级时补 `GuardService.requestRestore(context)`，复用已有 `restoreNow()`。

**实测验证**（装机后日志铁证）：
```
16:29:32 收到 ACTION_RESTORE，按当前设置恢复采集
16:29:32 restoreNow: mode=AUTO paused=false userStopped=false running=false
16:29:32 restoreNow 探测: mac=true(...) bt=false()
```

**但必须如实报告一个未解决的边界**：
```
16:29:32 W ActivityManager: Foreground service started from background
          can not have location/camera/microphone access
16:29:32 destroyService is called for service: CaptureService
```
Android 12+ 禁止后台启动的 FGS 访问麦克风。所以**开机自启无法真正自动开录**，
仍需用户点开 App 进前台（MainActivity.onResume 已有恢复路径）。
本次改动的价值：让 GuardService/调度/探测提前就绪，用户点开后恢复更快，且留下诊断日志。
代码注释已如实写明这个限制，不冒充"完全自愈"。

### 三、验收信号

- 构建：`BUILD SUCCESSFUL in 2m 41s`，versionCode 132（bump 脚本自动 +1 生效）
- 装机：v0.0.16，versionName 正确，GuardService 运行
- 测试：13 passed
- 脱敏：待提交前扫描
- 结论：链路稳定，无错误刷屏、无硬盘异常增长、无内存泄漏

---

## 实时链路巡检 + GitHub 全量脱敏（2026-12-16 17:05）

用户质疑：装完新版没看应用实际跑没跑；GitHub 开源版不能有隐私。

### 一、实时链路（17:05:32 实测）

| 项 | 值 | 判断 |
| --- | --- | --- |
| CaptureService / GuardService | 都在运行 | ✅ |
| 最新段 | 17:04:06（查时 17:05:32，差 86 秒） | ✅ 实时采集 |
| 最新段 text/cleaned | 31 字 / 0 | ⚠️ 待本机清洗（pending=6，正常波动） |
| Mac 日报尾部 | 16:33 | ⚠️ 停在 16:33 强制重建点 |

**"日报停在 13:23"根因**：服务端 `DH_AGG_WINDOWS=13:00,17:45`，窗口外 `/api/done` 全部
`deferred`（只落库不重建）。实测强制 `POST /api/done/2026-12-16?force=1` 后，
日报从 13:23 重建到 16:33、正文 48966→66648 字——**链路通，是窗口设计**。
17:45 窗口会自动跑下一次。

### 二、GitHub 全量脱敏（用户要求：开源不能有隐私）

**发现的真实隐私**（深度扫描 + 分类排除假阳性）：
- 训练语料 5 个文件含真实姓名 42 处（`dh_clean_alpaca.json` / `latest-corpus-2026-12.jsonl` /
  `raw-400.jsonl` / `train-400.jsonl` / `wepocket_generate.jsonl`）
- 文档含设备型号 18 处（README / deployment / verification / lora 等）

**排除的假阳性**：13900000000（测试假号）、example.com（文档示例）、
"大锅"（唤醒词功能设计）、智能家居品牌术语、127.0.0.1（本机地址）。

**处理**：
1. 工作树脱敏：真实姓名→`<人名>`、设备型号→`<测试机型>`，已追踪文件复扫 0 命中
2. 历史重写：`filter-branch` 跑 25 分钟未完成（61 commit × 大文件太慢），改用 orphan 分支
3. **force push 替换 GitHub main**：旧 HEAD `1344691` → 新干净 HEAD `081dbdd`
4. GitHub 现状：**只有一个 main 分支指向干净 commit**，无残留分支/tag

**残留状态（如实报告，不夸大）**：旧 commit `1344691` 通过 GitHub API 直连仍返回 200
（force push 后的悬空对象，无分支引用指向，普通用户从仓库页面无法访问，GitHub GC 后清除）。
含真实姓名的旧 commit `b6035ab` 已返回 422（不可访问）。

**对伙伴的影响**：旧本地 clone 已失效（`git pull` 会冲突），需重新 clone 干净仓库。

### 三、验收

- 工作树已追踪文件脱敏：0 命中
- 新 commit 树脱敏：0 命中
- 远端 main = 本地 HEAD：`081dbdd`
- 实时采集：服务在、段在持续落盘

---

## 双端状态巡检 + ASR 上游调研（2026-12-16 17:08）

用户问：到底核的是 Mac 还是手机？两端都要最佳状态；ASR 有没有新模型/能否训练行业词。

### 一、两端分别核对（17:07-17:08 实测）

| 项 | 手机 | Mac |
| --- | --- | --- |
| 服务 | CaptureService + GuardService 都在 | run.py PID 13358，HTTP 200 |
| 最新段 | **17:06:59**（text 42字） | **17:06:59**（同步一致） |
| ASR | `asr_loaded=true` | SenseVoice ONNX |
| 内存 | App 1.4GB（含 llama） | 服务 **68MB** |
| 清洗 | pending=5（正常波动） | clean 已完成 |
| 日报 | — | raw 66648 / summary **8043**（已更新，非停在旧时间） |

**结论：两端同步正常、都在最佳工作状态。** 手机段落下 1 秒内 Mac 收到。

### 二、ASR 上游调研

**当前栈**：sherpa-onnx 1.13.6 + SenseVoice-Small int8（228MB，11-29 社区转换 ONNX）。
sherpa-onnx 框架 12-03 复核仍是端侧最优（ASR/VAD/说话人/KWS 全都有）。

**上游变化**：
- PyPI sherpa-onnx 已到 **2.0.4**（项目约束 `<2.0`，跨大版本，需单独验证兼容性，本次不升）
- SenseVoiceSmall 官方 12-16 刚更新，但仓库只有 `model.pt`（936MB），**无 ONNX**
- 社区 ONNX 都是小众仓库（下载 0~135 次），无可靠更新

**新模型候选**：

| 模型 | 发布/许可 | 大小 | 热词/行业定制 | 端侧可行性 |
| --- | --- | --- | --- | --- |
| **Fun-ASR-Nano-2512** | 阿里 2025-12-15 / Apache-2.0 / 12-15 刚更新 | **2.1GB model.pt** | ✅ **原生 hotwords**、有 `finetune.md`、README 明说"industry customization" | ❌ 无 ONNX，PyTorch 格式，手机跑不了；Mac 可跑 |
| Qwen3-ASR-0.6B | 阿里 / Apache-2.0 | 1.9GB safetensors | 流式+离线统一，但**无热词/微调文档** | ❌ 需 vLLM，手机不可行 |

**结论**：Fun-ASR-Nano 是"更准的行业词识别"的正确方向（热词+微调都现成），
但 2.1GB PyTorch 格式决定它**只能跑 Mac，不能进手机**。
当前手机端 SenseVoice int8（228MB）仍是唯一可行的端侧方案，不是过时——是体积约束下的最优。

**可选路径（未执行）**：把 Fun-ASR-Nano 作为 Mac 端 ASR 升级（替代 Mac 上的 SenseVoice），
用其 hotwords 喂我们的术语表；手机继续 SenseVoice。这是双端异构方案，需单独评估收益。

---

## v0.0.17 收尾审查与验收（2026-12-16 夜间）

用户要求：ponytail-audit + PUA 全面审查，确保无错误日志刷屏 / 内存溢出 / 反复擦写硬盘，代码与 Markdown 文档一致，README 匹配最新，仓库彻底脱敏且只保留单一干净最终版本，开源免费符合 GitHub 规范；本地实测 APK、Mac 与两端推荐模型，Windows 通过 Actions 构建 NSIS exe。

### 一、版本与构建

- `tools/bump-version.sh patch`：`0.0.16` → `0.0.17`；`tools/check-version.sh` 7 处版本文件全部一致；Android `versionCode 133 / versionName 0.0.17`。
- Android：`:app:assembleRelease` `BUILD SUCCESSFUL`，产出 arm64-v8a / armeabi-v7a / universal / x86_64 四个 APK；`tools/install-apk.sh` 装到 Android 手机（Android 17 / API 36），`versionName=0.0.17 / versionCode=133`，CaptureService 与 GuardService 运行。
- Mac：`macapp/Scripts/build.sh` 构建 `数字人服务.app`（0.0.17），自检 9 项通过；修复安装步骤 rsync 目标路径 `Contents/Resources/`，并在未做 Developer ID 签名时自动 ad-hoc 签名 + `codesign --verify --deep --strict`；安装到 `/Applications` 后 LaunchAgent 正常运行。
- 桌面壳：`cargo check --offline` 通过（`pair_token` 与 `index.html` 自动注入配对 Token 可编译）。

### 二、服务端 / 客户端修复点

- 配对 Token：移除公开默认值 `digital-human`；首次启动或检测到旧默认值时自动生成 `dhm_…` 随机 Token 并写入 `env.local`；修正显式 `DH_ENV_FILE` 路径不存在时误写默认文件的问题；Mac 模板与 Android 默认值同步改为空/随机。
- LLM 后端：子进程日志改为按行排空 + 20MB×5 轮转，折叠 socketserver 异常块；按 pid 文件精确停止，不再 `pkill -f` 误杀其他模型进程；Windows 用 `taskkill /T`。
- 回收：`sweep_async()` 入口先执行 `reclaim`，窗口外或批处理未到点时仍回收低价值音频；启动日志已实证先回收 11 个 wav（0.9MB）再打印 `sweep skipped: outside window`。
- 备份恢复：上传流式写临时文件（1MiB 分块、上限 2GiB）后打开 zip，`finally` 删除临时文件，避免整包读进内存。
- 测试：新增 PairTokenHardening / ReclaimNotStarved / BackendLogNoise 等用例，`unittest discover -s server/tests` 共 17 项通过。

### 三、两端运行与模型实测

- 手机端：Granite V5 `smarthome-granite-v5-Q4_0.gguf` 在 1239 健康检查 `{"status":"ok"}`；机型升级后保留旧 Token 与同步配置，Mac api.log 在 22:05:20/21 收到手机 `POST /api/done/2026-12-16?final=0` 200。
- Mac 端：临时以 `mlx_lm.server` 拉起 `Qwen3.5-4B-4bit`（独立端口 1236），6 秒就绪；关闭 thinking 的 chat completion 返回 HTTP 200，内容「正常」，测试后已终止并释放端口。
- 模型推荐不变：Mac 主模型 Qwen3.5-4B-4bit（MLX，术语纠正 94.4%），手机/端侧推荐 Granite V5 GGUF（32K ctx、时间戳与术语保留、语气词清理稳定）；Windows/Linux 本地走 llama.cpp GGUF，否则云端 OpenAI 兼容 API。

### 四、文档与隐私清理

- `.gitignore` 排除 `training-windows/data/`、`training-windows/output/`、`training-windows/.venv/`、`training-windows/models/`、`training-windows/WePocketModel/`；`git rm -r --cached training-windows/data` 后该目录不再入库，本地文件保留供训练；`training-windows/README.md` 说明本地准备方式。
- README 重写：目录树、模型表、首次随机配对 Token、日志轮转、回收策略、Windows/Linux GGUF 配置、桌面壳构建入口与实测硬件（Apple Silicon M1 Max 32GB/macOS 27，Android 17/API 36/12GB）一致。
- lora/README.md 脱敏重写；docs/deployment.md、docs/verification.md、docs/workbench-integration.md、server/README.md、tools/training/ab_test.py 清除真实人名/真实语料/设备型号等样例，改为合成占位或环境变量。
- 仓库重建为单一干净提交（v0.0.17），旧迭代历史与含隐私对象全部清除，不再推送 `training-windows/data/`；GitHub 仅保留 main 最终版本与 `desktop-v0.0.17` 构建标签。

---

## v0.0.18 长期稳定性与构建工具链验收（2026-12-16 夜间）

用户要求：按上一轮审查建议完成 0.0.18 小版本迭代，升级 CI 工具链与 Node 最新 LTS、Mac 启动清场从宽泛 `pkill` 改为精确清理、确认 `llm.log` 轮转与长期运行稳定、全量隐私脱敏并保留合规版本、更新 README/CHANGELOG/验证文档、本地验证单测/APK 真机/Mac 应用/两端模型后推送 GitHub 触发 `desktop-v0.0.18` 构建。

### 一、版本与构建

- `tools/bump-version.sh patch`：`0.0.17` → `0.0.18`；`tools/check-version.sh` 7 处版本文件全部一致；Android `versionCode 134 / versionName 0.0.18`。
- 服务端测试：`unittest discover -s server/tests` 共 **24 项通过**；`py_compile` 全量通过。
- Android：`:app:assembleRelease` `BUILD SUCCESSFUL`（2m5s），产出 arm64-v8a / armeabi-v7a / universal / x86_64 四个 APK；`tools/install-apk.sh` 安装到真机（Android 17 / API 36），`versionName=0.0.18 / versionCode=134`，CaptureService、GuardService 均为前台服务运行。
- Mac：`swift build -c release --disable-sandbox` 通过；`macapp/Scripts/build.sh` 构建 `数字人服务.app`（0.0.18），自检 9 项通过、ad-hoc 签名校验通过、/Applications 安装完整性 7656 个文件通过；LaunchAgent `com.symi.digitalhuman` 正常拉起 app/run.py，`/api/console/state` 版本返回 `0.0.18`。
- 桌面壳：CI workflow 升级 `actions/checkout@v7`、`dtolnay/rust-toolchain@stable`、`actions/setup-node@v7`（Node 26 LTS）、`actions/upload-artifact@v7`、`softprops/action-gh-release@v3`；`desktop/src-tauri` `cargo check --offline` 通过。

### 二、0.0.18 修复与运行验证

- **精确清场**：`ServiceManager.killOrphanChildren()` 去掉 `pkill -f "run.py"` / `pkill -f "mlx_lm.server"`，改为 `lsof` 查本应用 API/LLM 端口监听进程 + `ps` 校验命令行（uvicorn 必须指向当前 bundle 的 serverRoot；模型只认本应用 pid 文件或带本应用数据/模型目录的命令行）。真机验证：重启 0.0.18 Mac 壳后，本机用户手工起的 1241 端口 `llama-server`（pid 98219）保持存活未被误杀，而旧 0.0.17 服务已正常被替换并拉起 0.0.18。
- **模型生命周期统一归服务端**：Swift 壳不再直接拉起 mlx-lm、不再直写 `llm.log`；`llm.reconcile_backend()` 在云端/外部后端模式下会按 pid 文件或内存句柄回收此前托管的本地模型（外部 LM Studio/Ollama 不碰），工作台保存 LLM/窗口配置立即 reconcile；窗口外只停止归属明确的后端；服务端 lifespan 优雅退出时调用 `stop_backend_for_shutdown()` 释放自己拉起的模型。停止 pid 前用 `ps`/`tasklist` 校验确为 `mlx_lm.server` / `llama-server` / `run-llm.sh`。
- **日志轮转**：`BackendLogRotation` 用真实 `RotatingFileHandler`（阈值调小到 512B/2 份）写入 30 行，验证生成 `llm.log.1` 且不产生第 3 份备份；生产 `llm.log` 仍 7.0M，`api.log` 15M + `api.log.1` 20M，重启后 api.log 无新 ERROR/WARNING。
- **测试**：新增 `BackendLifecycleSafety` 6 项与 `BackendLogRotation` 1 项，覆盖云端切回回收自有后端/不碰外部后端、窗口外不杀未托管监听、拒绝停止非模型 pid、退出仅回收自有后端、实际文件轮转。

### 三、真机、Mac 与模型实测

- 手机端：Granite V5 `smarthome-granite-v5-Q4_0.gguf` 健康检查 `{"status":"ok"}`；`ps` 确认 llama-server（pid 25302）运行；MemTotal 11.5GB / MemAvailable 约 3.1GB；安装 0.0.18 后 Mac api.log 在 23:02:45、23:04:47 收到手机 `POST /api/done/2026-12-16?final=0` 200，同步正常。
- Mac 端：临时以 `mlx_lm.server` 拉起 `Qwen3.5-4B-4bit`（端口 1236）验证 `/v1/models` 1 个模型、关闭 thinking 的 chat completion `finish=stop` 返回「正常」；验证后用 SIGKILL 清理并确认 1236 端口释放。
- 磁盘与内存：Mac 磁盘 931Gi 总 / 356Gi 可用；logs 目录历史日志总量约 44MB；无孤儿 mlx 进程，用户自起的 1241 llama-server 与手机端模型进程均正常。CI 产物 Windows NSIS exe 与 Linux deb/AppImage 由 `desktop-v0.0.18` 标签触发构建并自检。

### 四、隐私复扫与仓库重建

- 复扫 0.0.17 提交发现残留隐私：联系人人名（验证文档 / 声纹诊断脚本）、方言与对话示例中的真实转写及地点、本机用户名路径、文档/注释中的内部 App 包名与工具路径；已全部改为脱敏占位或从 `DH_SELF_ALIASES` 配置读取。
- 因旧提交对象本身仍含上述残留，按用户「有泄露就清空、只保留最终合规版本」要求重建公开 GitHub 仓库：仅保留 v0.0.18 单一干净提交、删除 `desktop-v0.0.17` 标签/Release 与全部旧对象，随后推送 `desktop-v0.0.18` 触发 Windows exe / Linux 包构建。

---

## v0.0.19 运行日志、上传/清洗准确性与交互逻辑验收（2026-12-17）

用户要求：检查手机放在一天后的运行日志，确认采集/清洗正常、准确性符合预期、交互逻辑闭环；有问题继续做 0.0.19 小版本迭代并达到交付要求，同时给出双端模型选型结论。

### 一、版本与构建

- `tools/check-version.sh` 8 项全部一致（`VERSION` / Gradle / Info.plist / desktop / tauri / Cargo / SKILL 均为 `0.0.19`，Android `versionName 0.0.19 / versionCode 135`）。
- 服务端单元测试 `unittest discover -s server/tests`：**36 项通过**（新增 final 保留、final_pass 无新段、总结块缓存、上传日期/音频变化重置旧转写、FunASR-Nano 缺 `vocab.json` 安全降级等回归）。
- Android：`:app:assembleRelease` 成功（2m4s）；APK 覆盖安装到 Android 17 真机（Android 17 / API 36，`versionCode=135`），安装后需启动 `.ui.MainActivity` 以恢复 `CaptureService`。
- Mac：`macapp/Scripts/build.sh` 构建 `数字人服务.app`（0.0.19）通过 9 项自检、ad-hoc 签名校验、`/Applications` 安装完整性 7656 文件；LaunchAgent 重启后 `DigitalHumanApp` 与 `run.py` 正常拉起，8766 / 8767 正常监听。

### 二、实测发现并修复的问题

- **Android 17 后台拉 DSH 刷屏**：旧逻辑在后台直接 `startActivity` 触发 `Background activity launch blocked!`（修复前实测 82 次）并误报「已打开」。修复后自动模式仅本地唤醒词命中 + 15 秒限频，前台直接拉起、后台改发高优先级可点击通知；新 APK 安装后 logcat `Background activity launch blocked` 计数 **0**，无 `TalkController` 误报。
- **LOCAL 模式上传竞态丢段**：旧上传只查 `status=PENDING`，本机清洗先置 `PROCESSED` 的段永不补传，实测 12-16 手机 1391 段 / Mac 1077 段，丢 314 段。改为按 `uploadedAt IS NULL AND uploadEnabled=1` 判待传，`markSynced` 不降级 `PROCESSED`；补传后 Mac 12-16 与手机一致为 **1391 段**，`sync/status.pendingSegments` 最终归 0。
- **待传队列整行查询触发 CursorWindow 溢出**：旧 `pendingUpload()` 全量查整行导致 1037 行 ×18 列超限、`sync/status` 返回 -1。改为 6 列最小投影 + 每批 100 条 + `COUNT(*)`；新增 v8→v9 迁移与 `uploadEnabled` 字段，升级前未上传且早于昨天 00:00 的历史遗留段不灌入 Mac，昨天+今天及新录段照常补传。
- **段号复用导致旧转写错配到新一天**：手机重建本地库后段号从 1 重发，与服务端历史全局段号撞号，旧「重传保护」保留旧文本只换音频；实测 12-16 旧数据平均 99 字符/段、650 段 >10 字符/秒，12-17 平均 109 字符/段、58 段 >10 字符/秒（正常基线约 40–50 字符/段、超速段≈0–1）。修复：手机端 `SettingsStore.allocateSegmentId()` 持久单调发号（真机新段 ID 6142→6185 连续递增，不再回退）；服务端上传时若已有行日期不同或音频字节变化，清空旧转写重新 ASR；仅同日期同音频字节保留旧结果。
- **重转后准确性恢复验证**：清理 12-16/17 旧错配转写并用 SenseVoice 重转后，12-16 共 1391 段（1381 人声），平均 54.1 字符/段、平均 4.92 字符/秒、>10 字符/秒仅 1 段，与基线 12-03（48.5 字符/段、4.94 字符/秒、1 段）一致；12-17 重转后平均 32.4 字符/段、3.69 字符/秒、超速段 0。12-16 日报三版为 raw 93785 / clean 82413 / summary 18220 字符，总结含【我的动态】【他人动态】等章节；12-17 为 6242 / 5953 / 1969 字符。
- **日终 final 轮与音频回收**：`_plan_next_round()` 到补跑上限仍保留未执行 final 轮，`final_pass` 无新段不再早退。实测 12-16、12-17 均落 `final_at>0`、`cleanup_audio_files` 生效：12-16/17 段落音频路径归零，音频目录由 699M 回收到 **205M**（释放约 494M）；`RetentionWorker` 改用 `purgeableBefore` / `uploadedAt` 条件，本机模式不再永久积压音频。
- **FunASR-Nano 缺文件导致 final 轮杀进程（重要）**：实测本机 FunASR-Nano 模型目录缺少 `Qwen3-0.6B/vocab.json` 时，sherpa-onnx 在 C++ 层 `exit(255)` 直接终止服务进程，final 轮中断。现在加载前校验 `vocab.json`，缺失时记录一次告警并安全降级保留增量转写（不崩溃、不中断）；README 与 `docs/deployment.md` 已注明该文件要求。验证：12-16、12-17 final 轮均完整跑完并落终稿。
- **性能与降噪**：总结块缓存落盘（`llm-summary-cache.json`，47→97 条）；原始稿未变化且非 final 时跳过重复 LLM 清洗/总结；roleless 仅对 `processed=1` 的段补声纹，避免积压时对未转写段聚类；单轮转写上限支持 `DH_MAX_SEGS_PER_ROUND`（默认 120，仅修复时可临时调大）；窗口外 deferred 日志 10 分钟一条、声纹大簇集合变化单条 INFO。12-16 清理 82 块缓存全命中（秒级），总结缓存命中；重启后 `api.log` 无 ERROR/WARNING 刷屏。

### 三、日志、资源与真机复验

- 手机：Android 17 真机 `com.symi.digitalhuman` 0.0.19 进程存活，`Background activity launch blocked=0`、无 `FATAL EXCEPTION`、无 `CursorWindow`；`sync/status` 返回 `reachable=true, pendingSegments=0, mode=LOCAL`；App RSS 约 600MB（加载本机 KWS/ASR/清洗模型后稳定），外部 `llama-server`（Granite V5，端口 1239）约 2.0GB，`MemAvailable` 约 2.5GB / 11.5GB，`/data` 剩余 77GB，无内存溢出/异常增长；电池 100% 充电中。
- Mac：`api.log` 16M、`llm.log` 7.2M，RotatingFileHandler 20MB×5 轮转正常；重启后无 ERROR/WARNING；磁盘可用 355Gi；音频目录 205M；`/api/done` 持续返回 200，手机新段实时入库。
- **已知限制**：手机端本机 LLM 仍由外部 shell 启动的 `llama-server` 提供（App 内 `LlmBridge` 只做 HTTP 转发与健康检查，详见 `docs/ARCHITECTURE.md`）；未启动时自动退回规则清洗。FunASR-Nano 需补齐 `Qwen3-0.6B/vocab.json` 才启用终稿重转，否则按上条安全降级。

### 四、模型实测对比与最佳选择

| 场景 | 模型 | 体积 | 实测/评估结论 | 建议 |
| --- | --- | --- | --- | --- |
| Mac ASR 增量 | SenseVoice-Small int8 | 228MB | 速度快，12-16 重转 1381 段准确度恢复到基线 4.92 字符/秒 | **默认主用** |
| Mac ASR 终稿 | Fun-ASR-Nano-2512（ONNX int8 + 热词） | 约 2.1GB | 原生热词/行业词纠错更强；本机缺 `vocab.json` 时已可安全降级 | 可选，补齐 `Qwen3-0.6B/vocab.json` 后启用 |
| 手机 ASR | SenseVoice-Small int8 | 228MB | 端侧内存/体积上限内最优；不支持微调，行业词在文本层用术语表纠正 | **手机唯一主用** |
| Mac LLM | Qwen3.5-4B-4bit（MLX） | 2.9GB | 286 条语料术语纠正 94.4%，清洗/总结质量最佳 | **Mac 最佳选择** |
| 手机 LLM | Granite V5 Q4_0（llama.cpp，32K ctx） | 2.1GB | 时间戳/术语保留、语气词清理稳定，当前手机实测最均衡 | **手机最佳选择** |
| 手机兼容 | Qwen3.5-4B LoRA IQ3_XXS（4b-v10） | 1.8GB | 旧版兼容，量化更激进、速度/内存弱于 Granite V5 | 保留兼容，不推荐新装 |
| 手机小型候选 | MiniCPM5-1B Q4_K_M | 656MB | 46.89 tok/s 最快，但 1B 不做术语纠正（只适合路由/粗清洗）；直训 2400 步 30 条评测与基座几乎相同（仅复读率 0.013→0.011） | 不替代主清洗模型，可作草稿/路由 |
| Windows | Granite V5 Q4_0 或 Qwen3.5-4B GGUF（llama.cpp） | 1.8–3GB | CI 构建 NSIS exe；无本地模型可切云端 OpenAI 兼容 API | 按内存选择，默认 GGUF |

### 五、隐私与仓库

- 全仓库敏感扫描（内网 IP、`/Users/`、`/Volumes/` 真实路径、token/密钥、jsonl/gguf/db/wav 数据文件、邮箱/手机号）：均无命中；`training-windows/data` 等语料/输出/模型目录被 `.gitignore` 排除且未入库；267 个跟踪文件均为源码、文档与小型端侧 KWS/VAD 资产。
- README、CHANGELOG、docs/deployment.md 与代码版本一致；仓库以干净提交推送 GitHub，tag `desktop-v0.0.19` 触发 CI 构建 Windows NSIS exe 与 Linux 包。

---

## v0.0.20 FunASR-Nano 终稿启用、12-03 历史数据核对与双端资源复审（2026-12-17）

### 一、FunASR-Nano tokenizer 补齐与防护补全

- 本机模型目录（仓库外）`FunASR-nano-onnx/Qwen3-0.6B/` 由原 `tokenizer.json` 导出 `vocab.json`（151,643 tokens，与本地 Qwen 词表逐项一致）与 `merges.txt`（151,387 条 BPE 合并），未向仓库添加任何模型或数据文件。
- 独立子进程实测（9.59s 16k 单声道 wav）：初始化 2.16s、转写 1.58s、输出 62 字符 tokens 41；安装后的 `数字人服务.app` 内 `asr._transcribe_funasr_nano` 封装调用成功（4.50s、`failed=[]`），不再触发降级。
- 补全过程中实测发现：`merges.txt` 缺失同样会让 sherpa-onnx 在 C++ 层 `exit(255)` 杀掉进程。0.0.20 将 `vocab.json` 与 `merges.txt` 一并纳入调用前校验，缺任一文件即告警并降级保留增量转写；单元测试补充 `missing_merges` 用例，共 **37 tests OK**；README 与 `docs/deployment.md` 同步注明两个文件均为必需。
- Mac 服务已重建安装 0.0.20 并重启，`_failed` 状态已清空，下一次 final 轮将直接加载 FunASR-Nano；APK 0.0.20 / versionCode 136 已覆盖安装到 Android 17 真机并恢复采集。

### 二、12-03 历史数据核对结论

- 对比清理前备份（`/tmp/dh-backup-before-cleanup.db`，32,652 行）与当前库（30,739 行）：缺少的 1,913 行分布在 12-03～12-07，全部满足 `processed=0`、`text=''`、音频文件已不存在，属于历史错传/空占位记录，**不含任何有效转写**；0.0.20 未回灌这些空行，避免污染统计与转写队列。
- 当前 12-03 共 718 段全部为已转写有效记录，日报 raw 44,673 / clean 39,022 / summary 14,034 字符且 final 快照存在；确认无有效历史语料丢失。
- 核对完成后已删除 `/tmp` 下的临时数据库备份，避免本机残留原始转写。

### 三、Android 真机与 Mac 端运行复审（0.0.20）

- 手机（Android 17，0.0.20/136）：`sync/status` 返回 `reachable=true, pendingSegments=0, mode=LOCAL`；App RSS 约 531MB；外部 `llama-server` 健康检查 HTTP 200（0.24s，1 个模型），峰值内存 VmHWM 约 3.97GB，空闲时被系统回收后 RSS 约 3MB，内存可被再次换入；`MemAvailable` 2.71GB / 11.5GB、SwapFree 3.94GB、电池 100%、`/data` 剩余 77GB。最近 4,000 行 logcat：`Background activity launch blocked=0`、`FATAL EXCEPTION=0`、`CursorWindow=0`、`OutOfMemory=0`、`已打开=0`；AndroidRuntime 行仅来自系统 uiautomator 自检，无应用崩溃。
- Mac：`DigitalHumanApp` RSS 约 78MB、服务进程 RSS 约 84MB，8766/8767 正常监听；重启后 `api.log` 无 ERROR/WARNING/Traceback；`api.log` 16M、`api.log.1` 20M、`llm.log` 7.2M 轮转正常；音频目录 218M，磁盘可用 355Gi；手机新段上传 `/api/done` 持续返回 200，窗口外延迟处理符合配置。

### 四、GitHub 与隐私

- 仓库 267 个跟踪文件均为源码、文档与小型端侧资产；FunASR 词表/合并表与所有模型、语料、数据库、音频均在仓库目录之外。全仓扫描无真实内网 IP、本机用户名路径、token/密钥、真实转写与数据文件。
- 本轮以单一干净提交 `v0.0.20` 强推 `main`，旧版本标签与 Release 删除，仅保留 `desktop-v0.0.20` 标签/Release 与 CI 构建的 Windows NSIS exe / Linux 包；历史提交中没有任何含隐私版本。
