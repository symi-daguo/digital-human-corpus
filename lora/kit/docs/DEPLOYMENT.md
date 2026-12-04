# 手机端智能家居清洗模型 · 部署方案

> 版本 2026-11-29 | 目标：把门店口语转写整理成干净书面稿，手机本地跑

---

## 一、先搞清三个概念（这决定你该选哪条路）

| | 量化 Quantization | 蒸馏 Distillation | 投机解码 Speculative |
|---|---|---|---|
| 做什么 | 同一模型压精度 fp16→int4 | 大模型教小模型，换模型 | 小模型猜、大模型验 |
| 体积 | 缩 4 倍 | 缩到学生大小 | **不变**（多一个小模型） |
| 质量 | **保留 95%** | 有损（学生容量决定） | **完全无损** |
| 速度 | 快 2–3 倍 | 变快（模型小了） | 快 1.5–2.2 倍 |
| 适用 | 都要用 | 手机 <=8GB 时 | 主模型慢时 |

**关键结论：量化必须做，蒸馏可选，投机按设备决定。**

---

## 二、体积对照（实测数据）

| 模型 | 精度 | 体积 | 手机 12GB | 手机 RSS |
| --- | --- | --- | --- | --- |
| Qwen3.5-4B | fp16 | 8.0 GB | ❌ | — |
| Qwen3.5-4B | Q8 | 4.0 GB | ⚠️ 勉强 | ~4.5 GB |
| **Qwen3.5-4B** | **Q4_K_M** | **2.4 GB** | ✅ **推荐** | **~3.5 GB** |
| Qwen3.5-2B | Q4_K_M | 1.2 GB | ✅ | ~1.5 GB |
| Qwen3.5-0.8B | Q4_K_M | 508 MB | ✅ 轻松 | 732 MB |

**12GB 手机可用约 11GB，4B Q4 只占 26%。**

---

## 三、推荐方案（按优先级）

### 方案 A：4B Q4（质量最优）
```
模型    Qwen3.5-4B-GGUF Q4_K_M  2.4 GB
内存    ~3.5 GB
质量    4B 级别（95%）
速度    手机预估 5–8 tok/s（1200 字约 3–4 分钟）
```

### 方案 B：4B Q4 + 0.8B draft 投机解码（质量+速度兼顾）★ 最优
```
主模型  Qwen3.5-4B-GGUF Q4_K_M        2.4 GB
草稿    Qwen3.5-0.8B-GGUF Q4_K_M      508 MB
内存    合计 ~4 GB
质量    与 4B 完全一致（无损）
速度    预估 15–20 tok/s（投机 2× 左右）
```

### 方案 C：2B Q4 + 0.8B draft（省内存）
```
主模型  Qwen3.5-2B-GGUF Q4_K_M   1.2 GB
草稿    Qwen3.5-0.8B-GGUF Q4_K_M 508 MB
内存    合计 ~2.2 GB
质量    2B 级别
速度    20–25 tok/s
```

### 方案 D：0.8B 蒸馏（已有，最快但精度不足）
```
模型    smarthome-lora-v1.0.0.gguf 10 MB + Qwen3.5-0.8B base 508 MB
内存    732 MB
质量    0.8B 级别（术语 94.4%，但非行业词汇会错）
速度    66 秒 / 1200 字
```

---

## 四、Windows 上的准备步骤

### 4.1 下载模型（在 Windows 上做，Mac 网络下不动）

**方案 B 需要两个文件**（推荐）：

```powershell
# 建目录
mkdir C:\smarthome-llm
cd C:\smarthome-llm

# 方式 1：用 huggingface-cli（推荐，支持断点续传）
pip install -U huggingface_hub
$env:HF_ENDPOINT="https://hf-mirror.com"

# 4B 主模型（约 2.4 GB）
python -c "from huggingface_hub import hf_hub_download; hf_hub_download('unsloth/Qwen3.5-4B-GGUF', 'Qwen3.5-4B-Q4_K_M.gguf', local_dir=r'C:\smarthome-llm')"

# 0.8B 草稿模型（约 508 MB）
python -c "from huggingface_hub import hf_hub_download; hf_hub_download('Qwen/Qwen3.5-0.8B-GGUF', 'Qwen3.5-0.8B-Q4_K_M.gguf', local_dir=r'C:\smarthome-llm')"
```

> **如果 unsloth 仓库没有对应文件名**，在浏览器打开
> `https://hf-mirror.com/unsloth/Qwen3.5-4B-GGUF/tree/main` 看实际文件名再替换。
>
> **如果 hf-mirror 限速**（实测可能只有 740 B/s），改用：
> - ModelScope：`https://modelscope.cn/models` 搜 `Qwen3.5-4B-GGUF`
> - 或直接在 Windows 上开代理访问 huggingface.co

### 4.2 下载 llama.cpp 预编译包

打开 https://github.com/ggml-org/llama.cpp/releases

下载 **`llama-*-bin-win-cpu-x64.zip`**（纯 CPU，最稳）或 `win-cuda-x64`（有 NVIDIA 卡时）

解压到 `C:\llama`

### 4.3 验证模型能跑

```powershell
cd C:\llama
.\llama-server.exe -m C:\smarthome-llm\Qwen3.5-4B-Q4_K_M.gguf --port 8080 -c 4096 -t 8
```

浏览器打开 `http://127.0.0.1:8080` 应能看到对话界面。**先确认这个能跑通，再往下。**

---

## 五、手机上安装

### 5.1 推送模型

```powershell
adb push C:\smarthome-llm\Qwen3.5-4B-Q4_K_M.gguf /data/local/tmp/
adb push C:\smarthome-llm\Qwen3.5-0.8B-Q4_K_M.gguf /data/local/tmp/
adb push C:\llama\llama-server.exe /data/local/tmp/   # 注意：需要 Android 版，见下
```

> **⚠️ llama.cpp 的 Windows 版不能直接在 Android 上跑。**
> 手机上需要 **Android arm64 版 llama-server**（本项目用的是静态编译版，21 MB）。
>
> **获取方式三选一**：
> 1. **从现有手机导出**（最快，前提是设备已装过）：
>    `adb pull /data/local/tmp/llama-server llama-server`
> 2. **Termux 编译**：`pkg install clang cmake git` 后按 llama.cpp 官方文档构建
> 3. **从项目 releases 找 android 构建**：https://github.com/ggml-org/llama.cpp/releases

```powershell
adb push scripts\llama-server-android-arm64 /data/local/tmp/llama-server
adb shell "chmod +x /data/local/tmp/llama-server"
```

### 5.2 启动（方案 B：4B + 投机）

```powershell
adb shell "/data/local/tmp/llama-server ^
  -m /data/local/tmp/Qwen3.5-4B-Q4_K_M.gguf ^
  -md /data/local/tmp/Qwen3.5-0.8B-Q4_K_M.gguf ^
  --spec-type draft-simple --spec-draft-n-max 8 ^
  --host 127.0.0.1 --port 1239 -t 6 -c 4096 --no-warmup"
```

### 5.3 端口转发 + 验证

```powershell
adb forward tcp:1239 tcp:1239
curl http://127.0.0.1:1239/health
```

返回 `{"status":"ok"}` 即成功。

### 5.4 测一段真实语料

```powershell
curl -X POST http://127.0.0.1:1239/v1/chat/completions ^
  -H "Content-Type: application/json" ^
  -d "{\"messages\":[{\"role\":\"system\",\"content\":\"你是逐字稿整理助手，把口语转写成书面稿，保留行首[HH:MM]与[说话人N]标签，专业术语原样保留。\"},{\"role\":\"user\",\"content\":\"[10:02] [说话人85] 嗯，那个，我们那个网关呢，就是你要先把它加到阿卡拉 Home 里头，然后然后再同步到 HA。\"}],\"max_tokens\":200}"
```

**预期输出**（含术语纠正）：
```
[10:02] [说话人 85] 网关需要先添加到 Aqara Home，再同步至 HA。
```

---

## 六、实测数据（Mac M1 Max，可作参考）

### 6.1 2B 基线（无投机）
```
tokens 946→900 | 输出 1234 字
prefill 661.6 tok/s | decode 103.7 tok/s | 墙钟 11 秒 | RSS 1515 MB
```

### 6.2 2B + 0.8B draft（投机）
```
tokens 946→900 | 输出 1234 字（与基线完全一致）
prefill 1099.8 tok/s | decode 89.1 tok/s | 墙钟 11 秒 | RSS 2214 MB
draft acceptance = 97.3%（793 accepted / 815 generated）
```

**结论：Mac 上投机反而慢 14%**，因为 M1 Max 跑 2B 本来就有 103 tok/s，不是瓶颈。
**手机上 CPU 弱得多，投机收益应显著为正**——这是需要实测验证的核心问题。

### 6.3 蒸馏模型实测（v1.0.0）
```
8 条含术语真实语料：术语保留 94.4% | 语气词删除 100% | 标签 131.7% | 改动 51.4%
1500 字耗时 66 秒 | RSS 732 MB
```

---

## 七、常见问题

| 现象 | 原因 | 解法 |
| --- | --- | --- |
| `failed to authenticate` | 手机未授权 ADB | 手机上点「允许 USB 调试」 |
| `llama-server: not executable` | 权限 | `adb shell chmod +x /data/local/tmp/llama-server` |
| 启动后 `health` 不通 | 端口未转发 | `adb forward tcp:1239 tcp:1239` |
| OOM / 被系统杀 | 内存不足 | 换 2B，或降 `-c 2048` |
| 输出很慢 | 未开投机 | 加 `-md` + `--spec-type draft-simple` |
| 投机没加速 | 主模型本来就快 | 正常现象，见 6.2 |
| 输出带 `Thinking Process:` | 思考模式 | 请求里加 `"chat_template_kwargs":{"enable_thinking":false}` |

---

## 八、术语库（识别率的关键）

`../terms/smarthome_terms.json` — **415 组 6 类**

| 类 | 数量 |
| --- | --- |
| 国内品牌 | 51 |
| 国际品牌 | 50 |
| 协议 | 65 |
| 平台 | 32 |
| 技术词 | 186 |
| **同音误写映射** | **31 组 139 条** |

**同音映射示例**（模型必须纠正）：
```
米加 → 米家        阿卡拉 → Aqara     凯恩克斯 → KNX
马特 → Matter      紫蜂 → Zigbee      四八五 → RS485
莫迪康 → Modbus    达利 → DALI        欧瑞伯 → 欧瑞博
```

实测：7 个同音词全部纠正成功。

---

## 九、文件清单

```
dh-kit/
├── docs/部署方案.md              本文件
├── (术语库在 ../terms/smarthome_terms.json)
└── scripts/
    ├── start-phone.sh            手机启动脚本（WiFi ADB）
    ├── test-quality.sh           质量测试脚本
    └── llama-server-android-arm64  Android 版推理引擎（如包内有）
```
