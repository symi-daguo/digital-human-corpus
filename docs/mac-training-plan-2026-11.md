# Mac 训练方案（M1 Max 32GB）

> ⚠️ **本文已过时（2026-11-29）**。原文结论「Mac 能训 0.8B，但训不了 2B/4B」已被推翻：
> Mac 实际跑通了 0.8B SFT（926 步，峰值 5.54GB）与 4B 推理（1500 字 13 秒）。
> **最新事实与产出见 [`../lora/README.md`](../lora/README.md)**。本文仅作历史记录保留。

---


## 一、Mac 的真实能力边界（实测数据）

```
MLX 0.32.4 | 默认 device = GPU | Apple M1 Max 32GB
GPU max_recommended_working_set_size = 25.0 GB
```

**25 GB 是统一内存的可用上限**（不是 4 GB 那种硬限制）。

上次失败的真实原因不是 Metal 限制，而是：**当时系统内存被占满**
（数字人服务 3GB + Docker 1.9GB + WorkBuddy 1GB + 微信 0.8GB + Ventura 1GB…），
MLX 申请 GPU 内存时被系统拒绝 → `[METAL] Insufficient Memory`。

**所以 Mac 能不能训，取决于「训练前能腾出多少内存」，不是硬件天花板。**

### 各模型在 Mac 上的可行性

| 模型 | bf16 LoRA 需求 | Mac 可行 | 备注 |
| --- | --- | --- | --- |
| **0.8B** | **4.4 GB** | ✅ **可行** | 需腾出 6 GB 以上 |
| 2B | 5–6 GB | ⚠️ 勉强 | 需腾 10 GB，风险高 |
| 4B | 约 10 GB | ❌ 不建议 | 系统常年有其他服务在跑 |

---

## 二、Mac 训 0.8B 的前置条件（按顺序做）

### 2.1 释放内存

```bash
# 看当前占用
ps aux | sort -k6 -rn | head -8

# 停 Docker（省约 2 GB，不影响已存的镜像）
osascript -e 'quit app "Docker"' 2>/dev/null || pkill -f "Docker Desktop"

# 停数字人服务（省 3 GB）—— 这是生产服务，停之前确认没有正在处理的日报
launchctl unload ~/Library/LaunchAgents/*digitalhuman* 2>/dev/null
pkill -x DigitalHumanApp 2>/dev/null
pkill -f "run.py" 2>/dev/null
pkill -f "mlx_lm.server" 2>/dev/null

# 关掉不用的图形应用
osascript -e 'quit app "WeChat"' 2>/dev/null
```

**目标**：`memory_pressure` 的 System-wide pressure **降到 50% 以下**，
`Pages free + inactive` 合计 **> 8 GB**。

### 2.2 训练参数（保守配置，专为 Mac 调）

| 参数 | 值 | 为什么 |
| --- | --- | --- |
| `--num-layers` | **8** | 全层 24 在 Mac 上峰值太高，先训 8 层 |
| `--max-seq-len` | **768** | 数据中位 873 token，768 截断少量长样本 |
| `--batch-size` | **1** | 最小峰值 |
| `--iters` | **400** | 约 0.5 epoch（6,185 条 / batch 1 ≈ 800 步/epoch） |
| `--learning-rate` | 1e-4 | 标准 |

**预估峰值内存 3.5–4 GB，单步约 0.6 秒 → 400 步约 5 分钟。**

先跑 400 步看 loss 能否降到 1.5 以下，能降再放量。

### 2.3 训练命令

```bash
APP="/Applications/数字人服务.app/Contents/Resources"
PYTHONPATH="$APP/site-packages" \
"$APP/python/bin/python3" -m mlx_lm lora \
  --model ~/Downloads/models/qwen35-0.8b-mlx \
  --train \
  --data ~/Downloads/mlx-v2/data \
  --iters 400 \
  --batch-size 1 \
  --learning-rate 1e-4 \
  --num-layers 8 \
  --max-seq-len 768 \
  --adapter-path ~/Downloads/mlx-v2/adapters-mac \
  --steps-per-report 20 \
  --val-batches 0
```

### 2.4 出什么问题就停

| 现象 | 立刻做 |
| --- | --- |
| `memory_pressure` > 90% | `pkill -f mlx_lm` |
| 系统开始卡顿 | 同上 |
| `Insufficient Memory` | 说明内存还不够，回到 2.1 继续腾 |

---

## 三、4070Ti 12G 能训到什么（这是重点）

| 模型 | bf16 LoRA | 12G 够吗 | 手机 12G 部署 |
| --- | --- | --- | --- |
| 0.8B | 4.4 GB | ✅ 轻松 | 732 MB |
| 2B | 5–6 GB | ✅ 够 | 约 1.5 GB |
| **4B** | **约 10 GB** | ✅ **刚好（余 2GB）** | 约 3–3.5 GB |

**4070Ti 的 12 GB 正好能训 4B。** 这是 Mac 做不到的档位。

对比 3070 8G：只能到 2B。**换成 4070Ti 后，4B 进入视野。**

---

## 四、推荐分工

```
白天（Mac，内存腾得出 8GB 时）
  └─ 训 0.8B v2 的「参数验证版」（400 步 / 8 层 / 5 分钟）
     ├─ loss 能降到 1.5 以下 → 说明数据与 prompt 没问题，值得上大模型
     └─ loss 卡住不动 → 先查数据，别浪费 GPU 时间

晚上（4070Ti 12G）
  ├─ 首选：训 4B bf16 LoRA（10GB，12G 刚好）
  │   MAX_LEN=1024 / EPOCHS=6 / r=32 / 全层
  │   手机部署约 3-3.5GB，12G 手机余 8.5GB
  └─ 备选：训 2B（5-6GB，稳，手机 1.5GB）
```

**为什么不白天直接上 4070Ti**：机器不在手边。Mac 白天的价值是
**用 5 分钟验证「数据 + prompt 这套组合是否有效」**，避免晚上花 2 小时训出一个同样只学格式的模型。

---

## 五、Mac 训练的真实短板（要认清）

| 项 | Mac | 4070Ti |
| --- | --- | --- |
| 峰值内存 | 与系统共享，容易撞墙 | 独立显存，稳定 |
| 速度 | MPS 未针对训练优化，慢 3–5 倍 | CUDA + cuDNN，快 |
| 可训规模 | 0.8B（腾内存后） | **4B** |
| 长任务稳定性 | 系统活动会干扰 | 不受影响 |

**Mac 适合做「短平快验证」，不适合做「主力训练机」。**

---

## 六、要不要现在试一把

Mac 当前状态：`空闲 918 MB / 可压缩 13.6 GB / 压力 87%`。

**要跑得先腾内存**——最小的两步是：

```bash
osascript -e 'quit app "Docker"'
osascript -e 'quit app "WeChat"'
```

能腾出约 3 GB。数字人服务（3 GB）要不要停，你定——停了按记忆里的流程
要重启三个进程（App + run.py + mlx_lm.server），约 15 秒恢复。

**腾完告诉我，我立刻跑 400 步验证版**（5 分钟出结果），确认这套数据和 prompt 有效之后再上 4070Ti。
