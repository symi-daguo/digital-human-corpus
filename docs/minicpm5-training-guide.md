# MiniCPM5-1B 端侧微调使用指南（公开版）

> 本文只讲**怎么用**工具链，不含内部训练方案与商业口径。
> 内部版资料（训练方案细节、成本口径、Windows 分工）不在公开仓库里。

> **历史指南说明（2026-12-16）**：当前手机端生产模型已切换为 Granite V5
> （`smarthome-granite-v5-Q4_0.gguf`，32K 上下文）；本指南保留用于 1B 端侧微调路线参考，
> 文中 `smarthome-4b-v10-IQ3_XXS.gguf` 指早期 4B GGUF 模型（仍兼容）。

## 一、这套东西解决什么问题

早期手机端用 `smarthome-4b-v10-IQ3_XXS.gguf`（1.8GB，llama.cpp，n_ctx=2048）做两件事：

| 用途 | 现状 | 问题 |
|---|---|---|
| **逐段清洗**（去口水/补标点/改书面语） | 7.7~10 秒/段 | 慢 → 待处理堆积 → 发热 |
| **日报总结**（全天内容 → 结构化卡片） | 必失败 | **n_ctx=2048 装不下全天 ~9000 token**，llama-server 直接返回 400 |

MiniCPM5-1B（1B，Apache-2.0）量化后 656MB，实测 **0.9~1.0 秒/段**（快 8~10 倍）、
**n_ctx 可到 16384**（上下文 ×8）。但它**只适合逐段清洗，不适合总结**——
基座跑日报总结会输出一堆乱码（实测），总结仍需 4B + 增量式改造。

## 二、前置条件

```bash
# MLX 虚拟环境（只支持 Apple Silicon）
python3 -m venv ~/mlx-env
~/mlx-env/bin/pip install mlx-lm mlx-audio numpy gguf

# 基座权重（bf16 safetensors）与 MLX 转换版
#   models/MiniCPM5-1B/          ← 原始 HF 权重
#   models/MiniCPM5-1B-mlx/      ← mlx_lm.convert 的产物（LoRA 训练用这个）

# 官方基线 GGUF（只用来提供词表/merges/chat_template 元数据）
#   /tmp/minicpm5-test/MiniCPM5-1B-Q4_K_M.gguf
```

⚠️ `/tmp` 会被系统清理。**把它挪到工作目录**再改 `TPL` 环境变量。

## 三、脚本清单

| 脚本 | 作用 |
|---|---|
| `prep_real_voice.py` | 从服务端真实语料库取真实录音段 → 4B 教师现场标答案 → MLX 训练格式 |
| `build_dataset.py` | 合并语料、统一形态、**按内容哈希去重与切分**、泄漏自检 |
| `eval_real_blind.py` | **真机盲测**：用训练集外的真实段评测，检测「复述/数字乱码/客服话术」 |

已有的：`pipeline.sh`（端到端）、`prep_mlx_data.py`、`run_smoke.sh`、
`hf_to_gguf.py`（自写 HF→GGUF）、`eval_gguf.py`、`ab_test.py`。

### 3.4 2026-12-03 新增的四个脚本

| 脚本 | 干什么 | 为什么需要 |
|---|---|---|
| `sanitize_audit.py` | 脱敏闸门（脱敏 + 残留强制掩码 + 复核清单） | **训练前的硬门槛**，见第五节 |
| `gen_tool_data.py` | 生成 HA 工具调用数据（窄工具集 `control_device`） | 语料里工具调用样本是 **0 条**，1B 不会调 HA |
| `prep_domain_data.py` | 把行业/知识/路由数据筛成「对话域」 | 语料里大部分是 DSH/工程知识，不是门店智能家居 |

---

## 四、完整流程

```bash
WORK=${WORK:-$HOME/mlx-train}     # 权重/数据/产物都在这；机器相关路径自己 export
V=${V:-$HOME/mlx-env}             # MLX venv
HERE=$(pwd)                      # tools/training
DB="$HOME/Library/Application Support/DigitalHuman/data/tenants/default/digitalhuman.db"

# ① 真实语料 → 教师标答案（实测 1.1 秒/段，enable_thinking 必须关）
$V/bin/python $HERE/prep_real_voice.py --db "$DB" \
    --prompt-file $PWD/../../lora/prompts/clean_strong_v1.txt \
    --out "$WORK/data/real_voice_strong.jsonl" --n 2400 --workers 4 --days 90

# ② 合并 + 统一 prompt + 哈希切分（去重 30%、泄漏自检）
$V/bin/python $HERE/build_dataset.py \
    --existing $WORK/data/phone_full.jsonl \
    --real $WORK/data/real_voice.jsonl \
    --real $WORK/data/real_voice_strong.jsonl \
    --sys-prompt-file $PWD/../../lora/prompts/clean_strong_v1.txt \
    --outdir $WORK/data/full3

# ③ 训练（实测 2400 步 ≈ 10 分钟，峰值内存 ~1.1GB）
cd $WORK && DATA=data/full3 ITERS=2400 LR=5e-5 GA=4 OUT=out3 \
    bash $HERE/pipeline.sh train 2400 5e-5 4

# ④ 合并 → 转 GGUF → 量化 Q4_K_M（实测 656MB）
DATA=data/full3 OUT=out3 bash $HERE/pipeline.sh build

# ⑤ 盲测（判据：复述/数字乱码/客服话术 必须为 0）
$V/bin/python $HERE/eval_real_blind.py \
    --model "$WORK/out3/minicpm5-1b-ft-Q4_K_M.gguf" --source phone --port 8965 --n 200 \
    --out "$WORK/out3/blind.json"

# ⑥ 推手机（n_ctx 默认 16384；日报总结要装下 ~9000 token）
PORT=1241 CTX=16384 bash $HERE/pipeline.sh deploy
```

### 4.1 手机端那颗 1B 要干两件事 → 两个任务域（2026-12-03）

手机端只放**一颗**模型（用户的硬约束：手机能全搞定就不部署服务端），它要干两件
形态完全不同的事，所以训练数据分**两个域**，各用各的 system prompt：

| 域 | system prompt | 数据 | 推理端入口 |
|---|---|---|---|
| 清洗域 | `lora/prompts/clean_strong_v1.txt`（强改写） | 真机口语改写 5,599 条 | 清洗流水线（`/completion` 手工拼 prompt） |
| 对话域 | 「你是智能家居管家…」（带 tools） | 行业/知识/路由 2,212 + 术语 316 + 工具调用 1,060 | 本机对话（`/v1/chat/completions`，带 tools） |

**混在一起会让模型在两个任务间摇摆**，所以两域数据用各自的 system prompt，
去重也**按域分开**（`build_dataset.py` 的去重键含 system prompt）。

### 4.2 工具调用数据怎么来的（语料里原本是 0 条）

```bash
# ① 合成（输入用真实语料的设备/区域/动作词 + 真实句式；标签用规则生成）
python3 gen_tool_data.py --out tool_data.jsonl --n 900 --neg-ratio 0.15 \
    --neg-file corpus_all.jsonl --neg-n 200
# ② 脱敏闸门（工具调用块是结构化内容，必须走保护区）
python3 sanitize_audit.py --sanitizer <内部>/scripts/sanitize.py \
    --in tool_data.jsonl --out tool_data.san.jsonl
# ③ 行业知识筛成对话域
python3 prep_domain_data.py --lf-dir <win>/data/lf --out domain_chat.jsonl \
    --v10-train <win>/data/lf/v10_train/train.jsonl --out-clean v10_clean.jsonl
```

三条设计决定：
1. **标签规则生成，不让教师生成**：工具调用的字段由合成参数直接给出，是确定的；
   让模型生成只会引入幻觉，而幻觉出来的标签会直接变成「危险操作被误执行」。
2. **工具集要窄**：只有一个 `control_device`，参数 area/device/action/value 四个。
   微软 Mage-VL-Cowork（4B，OSWorld 66.0）的结论：给能力有限的小模型，
   **一个清晰不冗余的选择空间，比一个「全都要」的工具箱更有价值**
   （去掉一个冗余工具：教师 +2.4 分，学生 +12.5 分）。
3. **必须带负样本**（15%）：知识问答/闲聊时**不该**出工具调用，否则模型会乱调。

### 4.3 工具调用数据的两条设计教训（2026-12-03 实测）

**① 金标必须能从 utterance 推断出来。**
原来「打开电视」（句子里没有区域）这种样本，金标却随机填了区域 →
模型学成「一律填最高频的那个区域」（实测都填「客厅」）。
→ 规则：**utterance 里没出现区域 → 金标的 area 就是「全部」**；
  区域分布用**均匀采样**，不要按频次加权。

**② 工具样本与「正常回答」样本的比例要够。**
第一版：知识样本 2,212 vs 工具样本 860 → 模型偏向「正常回答」，
14/40 的控制用例**没出工具调用**（复述输入）。
→ 工具样本提到 2,030、知识样本压到 1,200（`prep_domain_data.py --cap`）。

**③ 标签用规则生成，不让教师生成。**
工具调用的字段由合成参数直接给出，是确定的；让模型生成只会引入幻觉，
而幻觉出来的标签会直接变成「危险操作被误执行」。

## 五、训练前的脱敏闸门（2026-12-03 立，永久生效）

> **红线：真实隐私数据一律不进训练集。** 门店语料里有人名、手机号、地址、
> 密钥、内网 IP、文件名里的真名，以及不该进模型的商业敏感句。
> 模型会把训练集里的东西当成「可复述的知识」——隐私进了权重就等于被模型记住了。
> **脱敏没过 → 不许开训。**

### 5.1 闸门怎么跑

```bash
python3 tools/training/sanitize_audit.py \
  --sanitizer <内部>/corpus-minicpm5/scripts/sanitize.py \
  --in  data/raw/xxx.jsonl --out data/sanitized/xxx.san.jsonl
```

工具是**三段式**的，每段都有留证：

| 段 | 做什么 | 留证 |
|---|---|---|
| ① 脱敏 | 复用内部脱敏引擎（身份证/手机号/座机/银行卡/邮箱/密钥/路径/IP/公司名/人名 → 占位符）；商业敏感句整句剔除 | 逐类命中计数 |
| ② 残留强制掩码 | 引擎正则漏掉的形态（实测：邮箱紧贴中文时匹配不到）→ 强制换占位符 | 「引擎漏掉、我补掩码的」计数 |
| ③ 残留扫描 | 脱敏后再扫一遍 PII + **疑似人名复核清单**（只报不改） | 干净/有残留的结论 |

**退出码 0 = 可以开训；1 = 不要开训。**

### 5.2 实测踩到的四个坑（都是「以为干净，其实没干净」）

1. **人名词表不完整**：语料里 13 个真人称呼没进词表（单项出现 3~208 次，合计约 500 处）。
   → 词表要随每次新语料**重新扫**（用复核清单），不能只信上一轮的。
   → 词表在**内部工作区**，**绝不进公开仓库**（那等于把真名公开了）；
     公开文档只留计数与判定方法，不留字面。
2. **只洗白名单字段**：真实人名藏在 `heading` / `file` / `category` 这类字段里。
3. **只洗顶层**：真实人名藏在嵌套的 `meta` 里（`.meta.heading` / `.meta.file`）。
   → 现在是**递归洗所有字符串叶子**（`md5`/`source`/`tools` 除外）。
4. **机器生成的结构化内容被当自由文本处理**：
   - `<function name="control_device">…</function>` 被当 HTML 标签**整段剥掉**；
   - 受控的 system prompt「你是智能家居管家」被改成「某智能家居公司管家」。
   → 工具调用块与受控 system prompt 在脱敏前先换成哨兵、脱敏后再换回来。

### 5.3 中文人名怎么办

泛化正则（「XX总」「XX经理」）在智能家居语料里噪声极大（实测候选 414 种 / 1185 次，
真名不足 20 个）——「客厅总」「卫生间总」「汇总」会被误洗，破坏句子结构让模型学到残缺模式。
所以：**显式词表自动掩码 + 复核清单人工看**，不做泛化替换。

### 5.4 脱敏后的验收

```bash
# 递归终检（必须是 0；注意：空文件会「假通过」，所以先看行数）
for f in data/sanitized/*.san.jsonl; do wc -l < $f; done
```
2026-12-03 实测：**24,918 行扫描 → 残留 0 处**（手机号 / 真人名 / 密钥 / 本机路径全查）。

---

## 六、必须知道的坑（11 条）

### 1. ⭐ 转 GGUF 时 q/k 必须做 head 内行置换（不换 = 模型全废）

**这是本项目最贵的一个坑**：不置换时，模型能加载、能生成，但注意力全错——
输出要么是空、要么是「您好，我理解您的需求是：1. 2.」这种垃圾。
盲测崩坏率 76%，而**同一份权重在 MLX 里跑完全正常**，所以极难定位。

原因：HF/MLX 检查点里 `q_proj`/`k_proj` 的行序是「每个 head 内 d0..d127」
（half-split，RoPE 按 d 与 d+64 配对），而 llama.cpp 的 llama 架构按
**interleaved** 行序读（d0,d64,d1,d65,…，相邻维配对）。
不置换 → RoPE 配对错乱 → 注意力全错。

判定方法（不用猜）：
```python
# 官方基线 GGUF 与你的 HF 权重逐行相关：若「最佳匹配行号」不是原位，
# 而是有规律的排列，就是置换问题
sim = norm(官方行) @ norm(HF行).T
best = sim.argmax(axis=1)   # 官方第 i 行 ↔ HF 第 best[i] 行
# 正确答案：best = [0,64,1,65,2,66,...]（每个 head 内前后半交错）
```
`hf_to_gguf.py` 里的 `permute_qk()` 就是这个置换，与 `mlx_lm.gguf.permute_weights`
逐字一致（置换后与官方基线逐行相关 0.997，余下误差是 Q4 量化噪声）。

### 2. ⭐ 推理要用 `/completion`，不能用 `/v1/chat/completions`

MiniCPM5 的 chat 模板在 assistant 起始处会按 `enable_thinking` 追加
`<think>\n\n</think>\n\n`，而 mlx_lm 训练时 assistant 起始是**光秃秃的**
`<|im_start|>assistant\n`。多这一段 → 分布对不上 → 输出为空。

实测同一个模型：`/completion` + 手工拼 prompt → 正常改写；chat 端点 → 空输出。
所以 App 侧（`LlmBridge.forwardCompletion`）也是拼 prompt 后打 `/completion`：
```
<|im_start|>system\n{系统提示}<|im_end|>\n
<|im_start|>user\n{带标签的原文}<|im_end|>\n
<|im_start|>assistant\n
```
**不要加 think 块，也不要自己写 `<s>`**（llama.cpp 会自动补 BOS）。

### 3. ⭐ 评测脚本曾经把教师金标一起发给模型

`eval_gguf.py` 原来把整条 `messages`（含 assistant 的**金标**）当对话历史发出去，
模型看到金标直接抄回来 → base / ft / 金标三者逐字相同，19/30 条 base 与 ft 完全一致，
change 0.52 / term_keep 0.92 全是假象。已修：只发 `[system, user]`。

**教训**：任何「模型输出 == 参考答案」的评测，都要先确认参考答案没进上下文。

### 4. `enable_thinking` 必须关（教师生成阶段）
Qwen3.5 是思考型模型。不关会先吐一段 "Thinking Process:"，
**慢 3.5 倍**（1.1 秒/段 → 3.8 秒/段），而且输出没法用。

### 5. 训练与推理的 chat template 必须逐字一致
GGUF 里的 `tokenizer.chat_template` 决定 llama.cpp 怎么渲染 prompt。
**训练用哪个 tokenizer，就用哪个模板转换 GGUF**，
不要从别处搬一个「官方模板」——不一致时模型会安静地输出乱码。
（system prompt 同理：训练用 `lora/prompts/clean_strong_v1.txt`，
推理必须逐字相同，App 构建时由 Gradle 拷进 assets，单一事实来源。）

### 6. **改写幅度决定 1B 能不能学会**
这是本轮最贵的教训：

| 教师的 prompt | 数据里的改写幅度 | 1B 学到的行为 |
|---|---|---|
| 手机端 SYSTEM_PROMPT（第 8 条「不要改写原意」） | 27.8% | **退化成复述输入** |
| `clean_strong_v1.txt`（要求「口语改书面语」） | 57.9% | 才学得到真正的改写 |

**1B 模型学「小改动」比学「改写」容易得多。**
数据里改写幅度低于 ~40%，它就会退化成复述 —— 而复述在指标上看不出来
（fill_cut / term_keep 依然是漂亮的 1.000 / 0.960），只有专门的检测器才抓得到。

### 7. 训练遇到 NaN：多半是「超长样本被截断，标签整段被 mask」

症状：loss 从正常的 0.8~3.1 突然变 `nan`，而且**紧跟在一句警告之后**：

```
[WARNING] Some sequences are longer than 1024 tokens. The longest sentence 1183 will be truncated to 1024.
   275      1.563 ▼        59     18.2k
   280      nan ▲          72     18.4k
```

原因：样本被截到 `--max-seq-length` 之后，**assistant 段可能被整段切掉** →
标签全是 -100 → loss = 0/0 = **NaN** → 梯度 NaN → 权重全变 NaN，后面所有步都是 nan。

处理：
1. `build_dataset.py` 加 `--max-tokens`（默认 1024）→ **训练前**按**真实模板渲染长度**
   过滤超长样本（实测 8,797 条里丢掉 380 条，最长 6,675 token）。
2. 训练脚本加 NaN 护栏：日志里出现 `nan` 立刻中止，别让它跑完训出废权重。
3. 注意 `apply_chat_template` 的返回类型（transformers 5.x 可能是 list/BatchEncoding，
   不是 str）——长度计算要自己再 tokenize 一次，而且**别用 `except: n=0` 吞异常**
   （吞了就等于没过滤，训练照炸）。

### 8. 工具调用要用**结构**指标，不能用四项指标

`eval_tool_call.py` 的判据：
- 控制样本：必须出 `<function name="control_device">`，且 **area/device/action 全对**
- 负样本：**必须不出** function 调用（否则模型乱调设备）

⚠️ 再强调一次金标泄题：评测时**只发 `[system, user]`**。
把含 assistant（金标）的整条 messages 发过去，模型会续写金标——
**eval_gguf.py 与 eval_tool_call.py 上都踩过一次**，现在两个脚本都加了注释。

### 9. ⚠️ 工具调用标签是 CONTROL token，而 `-sp` 会把输出搞坏

MiniCPM5 词表里这几个 id 是 **CONTROL token**：

| id | 文本 | 类型 |
|---|---|---|
| 18 | `<function` | CONTROL |
| 19 | `</function>` | CONTROL |
| 20 | `<param` | CONTROL |
| 21 | `</param>` | CONTROL |

llama.cpp **默认不打印 control token** → 工具调用被剥成
` name="control_device"> name="area">厨房 name="device">空调 name="action">打开`
（标签没了，参数还在）。

`-sp`（special tokens output enabled）确实能把标签打出来，**但在这两版 llama.cpp 上
会直接把输出打成 `******` / ` ```` ` 垃圾**（Mac b12774 与手机 b12843 都复现）。
所以：**`-sp` 不可用**，结构化工具调用这条路暂时走不通 → **改走自然语言**：
让模型输出「将客厅灯光打开」这种句子，由 Hermes 的规则层解析（实测 14/14 = 100%）。

### 10. ⭐⭐ Mac 上的 llama.cpp 跑不了 MiniCPM5 —— Mac 侧评测数字全部作废

实测（2026-12-04）：Mac 的 llama.cpp **1.1.0 (build 12774)** 加载
**官方基线 GGUF** 也输出 `****** ****** ****` 垃圾；
而手机上的 **1.1.0-dev (build 12843)** 跑同一个官方 GGUF 正常。

⇒ **此前所有在 Mac 上跑出来的评测数字（76% 崩坏、2%、42.5%、0%……）都是这台机器的
bug，不是模型的问题。**
→ **评测必须在手机上跑**（或用与手机同版本的 llama.cpp）。
→ 换运行时后必须重跑一遍基线，别拿旧数字下结论。

### 11. 手机端 chat 端点能用，Mac 端那版不能用（实测）

同一个模型、同一段 prompt：

| 运行时 | `/v1/chat/completions` | `/completion`（手工拼 prompt） |
|---|---|---|
| 手机 llama.cpp **1.1.0-dev** | ✅ 正常 | ✅ 正常 |
| Mac llama.cpp **1.1.0 (build 12774)** | ❌ 空输出（还报 peg-native 格式错） | ✅ 正常 |

→ **Mac 上的评测一律走 `/completion`**（`eval_real_blind.py` / `eval_gguf.py` 已切）；
**手机上的对话域走 `/v1/chat/completions` + tools**（对话域需要 tools 块，
chat 端点由 llama.cpp 用模板渲染，手工拼容易和模板不一致）。

### 12. 四项指标测不出崩坏
`eval_gguf.py` 的 change / term_keep / ts_ok / fill_cut 在模型输出乱码时
**依然是漂亮数字**（短输出天然高分）。所以必须用 `eval_real_blind.py`
的三个崩坏检测器：
- **复述 prompt 条目**：「1. 必须删除重复内容。」（不含客服词，靠关键词+编号开头检出）
- **数字乱码**：「41 41 41 41…」（数字占比 > 45%）
- **客服话术**：「您好 / 请问 / 我理解您的」

⚠️ 这三个检测器也会**误报**正常输出（正文里出现「必须确保」被判复述；
数字多的正常句被判乱码）。2026-12-03 真机盲测 200 段里 4 段被判崩坏，
逐条人工看过全是误报 —— **真实崩坏率 ≈ 0**。


## 七、数据泄漏

原版切分是**随机切** → 同一段口语的不同改写变体跨集 →
**实测 test 前 30 条里 9 条在 train 里（泄漏率 30%）**，指标因此偏乐观。

`build_dataset.py` 改成**按 user 内容 md5 哈希分桶**，同段变体必进同一集，
切完会打印跨集重叠 md5 数（应为 0）。

## 八、边界

- **1B 只能替清洗，不能替总结、不能替知识问答、不能替工具调用**
  （后三项实测崩坏）。
- 真机盲测集用「当天本机模式没上传到服务端」的段 → 天然不在训练集里。
- 训练语料含真实门店对话，**只落本机**（`tools/training/data/` 已 gitignore）。
- 换机跑之前先确认：`WORK`、`V`、`MLXMODEL`、`TPL` 四个路径。

## 九、当前实测数据（2026-12-03）

### 9.1 训练与数据

| 项 | 值 |
|---|---|
| 训练 | 3000 步 / lr 5e-5 / GA 4 / 峰值 RSS 2.87GB / swap 0 / 约 30 分钟 |
| 脱敏后语料 | 24,918 行 → 递归终检 **残留 0 处** |
| 数据集（full6） | 13,288 → 去重 **9,231**（清洗域 5,599 / 对话域 3,632） |
| 超长过滤 | 丢 257 条（最长 4,501 token）——不丢会 NaN |
| 跨集泄漏 | **0**（按 user 内容 md5 哈希分桶） |
| 清洗域改写幅度 | 中位 **50.1%**（p10 8.9%） |
| 工具调用数据 | 2,330 条（控制 2,030 + 负样本 300），标签规则生成 |

### 9.2 能力对照（**全部在真机上跑**，Mac 侧数字不可信，见坑 10）

| 能力 | 结果 |
|---|---|
| 清洗（真机盲测 200 段，训练集外） | 有输出 **200/200**；客服话术 **0**；复述 **0**；数字乱码 3（全是数字密集原句的误报）→ **真实崩坏 ≈ 0%**；输出/输入长度比 0.878；术语保留 0.983 |
| 清洗（基座，未微调） | term_keep **0.000** → 微调后 0.863（能力是微调带来的） |
| HA 意图（自然语言，Hermes 规则层那条路） | **14/14 = 100%**（手机 chat 端点实测） |
| HA 工具调用（XML 结构化） | 首轮 42.5%（区域乱填 + 不出调用）；修数据后模型在 llama.cpp 上退化 → **待办，见 9.5** |

### 9.3 速度与资源（真机：红米 <测试机型> / 骁龙 8s Gen 4 / 11.5GB）

| 项 | 值 |
|---|---|
| 1B Q4_K_M 常驻 | llama-server RSS **1.26GB**；MemAvailable **3.9~4.5GB**（4B 时只有 2.6GB） |
| 清洗速度 | 约 0.9 秒/段（4B 是 7.7~10 秒/段） |
| 日志 | 手机端 llama 日志 < 90KB/天量级（轮转脚本见 start_v7.sh） |

### 9.4 待办：对话域会污染清洗域

第 5/6 轮把「对话域」（管家 prompt + tools）并进训练后：
- **MLX 里模型正常**（清洗 prompt 的 top-1 token 就是正确改写的首字）
- **llama.cpp 里清洗域直接退化成 `******` 垃圾**，而对话域输出正常

同一份权重、两种运行时两种结果 → 不是转换问题、不是行序问题（置换/不置换的 out3 在手机上都正常），
**是「加了对话域之后模型在 llama.cpp 上变得脆弱**。
已排除：标签掩码错位（对齐正确）、数据里有复述/带标签样本（没有）、权重溢出 F16（没有）。

### 9.5 已知边界

- **1B 不做日报总结**（要 4B 的归纳能力）→ 总结挪到桌面端，手机保留规则版兜底。
- **术语纠正仍弱**（凯恩克斯→KNX 这类精细活）→ 留给 4B。
- **离线（无桌面端）时设备控制**：1B 能出结构化工具调用，但**执行端需要 HA 凭据在手机上**，
  这是一个产品/安全决策（凭据放哪），还没做。
