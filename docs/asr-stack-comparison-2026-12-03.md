# 手机端 ASR 技术栈对比（2026-12-03）

> 回答：有没有更好的开源方案替代我们现在这套？为什么这么耗电？

## 一、先说结论

**sherpa-onnx 就是当前最优解，没有更好的替代品。**

问题不在「选错技术栈」，在**两个用法问题**：
1. **ASR 跑在 CPU 上**，手机有 Hexagon NPU 但没用
2. **4B 清洗模型常驻 2.9GB**，不管有没有活干

## 二、开源方案对比（2026-12 实查）

| 项目 | Stars | 覆盖能力 | 手机支持 | 内存 | 结论 |
| --- | --- | --- | --- | --- | --- |
| **sherpa-onnx** | **16.4k**（+713/30天） | ASR / TTS / 说话人分离 / VAD / KWS / 增强 / 对齐 | Android/iOS/HarmonyOS，**12 种语言绑定** | 模型决定 | **我们现在用的，最优** |
| whisper.cpp | 55.8k | **只做 ASR** | Android/iOS | **1~4 GB** | 只做 ASR，我们没有的它也没有，换过去是降级 |
| faster-whisper | 27.2k | 只做 ASR | 服务器为主 | 比 whisper 少 4 倍 | CTranslate2，Android 支持差 |
| WhisperLiveKit | 11.3k | 流式 ASR + 翻译 | **Python 服务器** | — | 要跑服务器，不适合手机 |
| FunASR（阿里） | — | ASR + VAD + 标点 | Python 为主 | — | SenseVoice 的娘家，但端侧绑定不如 sherpa |

**为什么 sherpa 是唯一解**：

它一个库同时提供：
- **ASR**（我们用 SenseVoice）
- **VAD**（我们用 Silero）
- **说话人分离/声纹**（我们用 3D-Speaker CAM++）
- **KWS**（唤醒词，我们已内置）
- **标点恢复**（`Add punctuation` — 我们**没用**）
- **语音增强**（GTCRN/DPDFNet — 2.0 有，我们**没用**）

**换 whisper.cpp 意味着**：ASR 有了，但 VAD、声纹、KWS、标点全要另找方案。

## 三、我们真正的两个浪费

### 浪费一：ASR 跑 CPU，NPU 闲着

**手机实测**：

```
芯片      SM8735（骁龙 8s Gen 3）→ Hexagon NPU
QNN 库    /vendor/lib64/libQnnHtp.so        ✓
          /vendor/lib64/libQnnHtpNetRunExtensions.so ✓
          /vendor/lib64/libQnnSystem.so     ✓
          /dev/fastrpc-cdsp                 ✓
当前 ASR  provider = "cpu"（代码写死）
```

**NPU 完整可用，但我们的代码里 `provider = "cpu"`。**

**代价**：CPU 跑 ASR 的功耗约为 NPU 的 **5~10 倍**（同等工作量）。

**为什么没用上**：sherpa-onnx **没有 QNN 预编译包**（v2.0.3 只有 CPU / Rockchip NPU / 纯 ONNX），要用必须自己编译：

```bash
# 需要 Qualcomm AI Engine Direct SDK
cmake -B build-qnn \
  -DSHERPA_ONNX_ENABLE_QNN=ON \
  -DQNN_SDK_ROOT=/opt/qnn-sdk \
  -DANDROID_ABI=arm64-v8a \
  -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake
```

**工作量估算**：
- 装 Qualcomm SDK + 交叉编译：1~2 天
- 模型转 QNN 格式（SenseVoice ONNX → QNN context binary）：1 天
- 真机调试：1~2 天
- **总计 3~5 天，有失败风险**（QNN 对模型算子支持有限，SenseVoice 的某些算子可能不支持）

### 浪费二：4B 常驻 2.9GB，即使没活干

`llama-server` 启动后**权重一直在内存里**，不会因为空闲就释放。
手机的 zram 会把它换出去（我们之前看到 SwapPss 5GB），然后推理时又要读回来。

**当前状态**（12-03 实测）：

```
llama-server  RSS 2.96 GB（4B）+ 280MB（BotPsy 草稿）= 3.24 GB
MemFree       430 MB
Swap 已用     3.4 GB
```

**这部分是刚性的**——除非不常驻。但常驻有充分理由：加载要 10 秒，用户说话时等不起。

## 四、省电的三个真实路径（按性价比）

### 路径 A：把 ASR 切到 NPU（省电最多，但工作量大）

**预期**：ASR 部分功耗降 **80~90%**（CPU → NPU）。

**前提**：编译 QNN 版 sherpa + 转模型，**3~5 天，有失败风险**。

**值得做的理由**：ASR 是**每次说话都跑**的，比清洗频率高。

### 路径 B：清洗门控（已实现，v1.3.23）

**预期**：4B 调用率 100% → 20~30%，**大模型功耗降 70~80%**。

**已完成**，等新录音验证。

### 路径 C：DSH 按需启动（用户可控）

**现状**：DSH 常驻 194MB + Node 引擎，即使不用也在跑。

**做法**：不用时手动停掉，或设置「闲置 30 分钟自动退出」。

**预期**：省 200~300MB 内存 + 少量电。

## 五、关于「充电不进去」

**今天实测**：

```
AC powered: true
status: 2（正在充电）
level: 97%
temperature: 30.4°C
```

**现在充电正常**。你之前遇到的「充不进去」可能是：

1. **温度保护**：电池 > 40°C 时系统会限制充电电流（这是**手机的保护机制，不是故障**）
2. **边充边满载**：充电功率 < 耗电功率 → 电量不涨

**根治**：降低满载时间（路径 B 已完成，路径 A 待做）。

## 六、如果一定要换技术栈

**唯一值得考虑的替代**：**FunASR-Nano 或 Paraformer**（更小的中文 ASR）

| 模型 | 体积 | 中文准确率 | 我们能不能用 |
| --- | --- | --- | --- |
| SenseVoice-Small（当前） | **228 MB** | 基准 | — |
| Paraformer-zh | **约 100 MB** | 略低（流式场景） | sherpa 支持，可换 |
| Whisper-tiny | 约 75 MB | **明显低**（中文弱） | sherpa 支持，不推荐 |

**Paraformer 值得一试**：体积小一半，中文还行，**sherpa 直接支持**（不用改代码，只换模型文件）。

**但**：SenseVoice 是**非流式**（整段转写），Paraformer 有流式版（边说边出字）。我们本来就是整段处理，换 Paraformer 主要是省内存。

## 七、结论

| 问题 | 答案 |
| --- | --- |
| 有没有更好的开源 ASR 项目？ | **没有。sherpa-onnx 覆盖最全、最活跃、绑定最多** |
| 我们为什么耗电？ | **ASR 跑 CPU（NPU 没用）+ 4B 常驻** |
| 最值得做的优化？ | **① 清洗门控（已做）② ASR 切 NPU（3~5天）③ DSH 按需** |
| 充电不进去怎么办？ | **降低满载时间；温度 > 40°C 时系统会限流，是保护不是故障** |

**下一步优先级**：
1. **验证门控效果**（等你说几句话，我 5 分钟能出比例）
2. **试 Paraformer**（换模型文件，半天能验证，省 128MB 内存）
3. **QNN 编译**（3~5 天，收益最大但风险也最大）
