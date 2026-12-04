#!/usr/bin/env python3
"""训练语料脱敏审计（2026-12-03）。

**为什么这是训练前的硬门槛**
真实门店语料里有人名、手机号、地址、密钥、内网 IP、以及不该进模型的商业敏感句。
这些一旦进了训练集，模型就会把它们当成「可复述的知识」——等于把隐私喂进权重。
所以任何训练前，所有要进训练集的语料都必须先过这里，且**审计计数要留证**。

## 脱敏引擎

用现成的那套（与 `server/app/redact.py` 同源）：
`daguo/corpus-minicpm5/scripts/sanitize.py`（v2.0，规则全文见 win-training-kit/docs/SANITIZE_RULES.md）
- `sanitize(text)`：身份证/手机号/座机/银行卡/邮箱/密钥/路径/IP/公司名/人名 → 占位符
  （协议名 KNX / Aqara / 米家 / HomeAssistant 只做空格归一，**不会被抹掉**）
- `strip_commercial_sentences(text)`：价格/成本/股东等商业敏感整句剔除
  （不放占位符——占位符本身就是训练信号泄漏）

## 用法

```bash
python3 sanitize_audit.py \
  --sanitizer /path/to/corpus-minicpm5/scripts/sanitize.py \
  --in corpus.jsonl --out corpus.san.jsonl \
  --in real_voice.jsonl --out real_voice.san.jsonl
```

退出码 0 = 全部干净；1 = 仍有残留 PII（不要拿去训练）。
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import sys
from pathlib import Path

# 脱敏后再扫一遍：这些命中就说明引擎漏了，必须人工看。
#
# 三条排除规则是实测踩出来的（不是放水，是它们的形态本身不是 PII）：
#   ① `espressif32@6.13.0` / `pnpm@11.5.3` —— npm 包名@版本号，不是邮箱
#   ② `password=<SECRET>` —— 值已经是占位符，说明引擎脱敏过了
#   ③ `oldPassword: string` / `POSTGRES_PASSWORD: ${VAR}` —— 类型声明与环境变量引用，
#      不是密钥字面量。判定密钥必须是**字面量**：不含 $ / < / ( ，且不是 TS 类型名。
_SECRET_LITERAL = re.compile(
    r"(?i)(?:api[_-]?key|secret|token|password|passwd)\s*[:=]\s*"
    r"(\"[^\"]{8,}\"|'[^']{8,}'|[A-Za-z0-9_\-\+/=]{12,})"
)
_NOT_A_SECRET = re.compile(
    r"(?i)^(?:string|number|boolean|unknown|any|null|undefined|void|object|"
    r"min\(|max\(|true|false)\b|[$<]"
)
# 密钥字面量里出现空白 → 是代码片段不是密钥（实测：`Token=" in c:\n tok = c.split("`）
_SECRET_HAS_SPACE = re.compile(r"\s")


def _real_secret_hits(text: str):
    out = []
    for m in _SECRET_LITERAL.finditer(text):
        val = m.group(1).strip("\"'")
        if _NOT_A_SECRET.search(val) or _SECRET_HAS_SPACE.search(val):
            continue
        out.append(m.group(0))
    return out


RESIDUAL = {
    "手机号": re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"),
    "身份证": re.compile(r"(?<!\d)\d{17}[\dXx](?!\d)"),
    "邮箱": re.compile(r"(?<![\w.+-])[\w.+-]+@(?![\w-]*\d)[\w-]+\.[a-z]{2,24}\b", re.I),
    "银行卡": re.compile(r"(?<!\d)\d{16,19}(?!\d)"),
    "密钥前缀": re.compile(r"\b(sk-[A-Za-z0-9_\-]{16,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{12,})"),
    "本机路径": re.compile(r"/Users/[A-Za-z0-9._-]+|/Volumes/[A-Za-z0-9._-]+"),
    "内网IP": re.compile(r"\b(?:10|192\.168|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}\.\d{1,3}\b"),
}


def load_sanitizer(path: str):
    spec = importlib.util.spec_from_file_location("corpus_sanitize", path)
    if spec is None or spec.loader is None:
        raise SystemExit(f"加载脱敏引擎失败: {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    for fn in ("sanitize", "strip_commercial_sentences", "stats_snapshot"):
        if not hasattr(mod, fn):
            raise SystemExit(f"脱敏引擎缺少 {fn}()，不是预期的 corpus-minicpm5/scripts/sanitize.py")
    return mod


# 这些字段不参与脱敏（结构/索引，不是正文）
_SKIP_FIELDS = {"source", "md5", "tools"}


def iter_text_leaves(obj, skip=_SKIP_FIELDS):
    """递归产出 (容器, 键, 文本) —— 覆盖**所有层**的字符串叶子。

    ⚠️ 必须递归（2026-12-03 连续踩到两次）：
      ① 只洗白名单字段（instruction/output）→ 真实人名藏在 heading / file / category 里
      ② 只洗顶层 → 真实人名藏在嵌套的 meta 里（.meta.heading / .meta.file）
    一律「所有字符串叶子都洗」，结构字段（md5/source/tools）除外。
    """
    if isinstance(obj, dict):
        for k, v in obj.items():
            if k in skip:
                continue
            if isinstance(v, str):
                yield obj, k, v
            else:
                yield from iter_text_leaves(v, skip)
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            if isinstance(v, str):
                yield obj, i, v
            else:
                yield from iter_text_leaves(v, skip)


def set_text_field(container, key, value):
    container[key] = value


# ── 受控内容保护区 ──────────────────────────────────────────────
# 脱敏引擎是给**自由文本**设计的（它把 HTML 标签剥掉、把「智能家居」当公司名泛化）。
# 但训练数据里有两类**机器生成的结构化内容**不能走那套规则：
#   ① <function name="control_device">…</function> —— 会被当 HTML 标签整段剥掉
#   ② 受控的 system prompt —— 「你是智能家居管家」会被改成「某智能家居公司管家」
# 所以：先把这些块换成哨兵，脱敏完再换回来。哨兵不含 '<'，也不会被任何规则命中。
_XML_BLOCK = re.compile(r"<function\b.*?</function>", re.S)
_SENTINEL = "__DH_PROTECT_{}__"


def _protect_blocks(text: str):
    store = []

    def rep(m):
        store.append(m.group(0))
        return _SENTINEL.format(len(store) - 1)

    return _XML_BLOCK.sub(rep, text), store


def _restore_blocks(text: str, store):
    for i, blk in enumerate(store):
        text = text.replace(_SENTINEL.format(i), blk)
    return text


def sanitize_obj(san, obj):
    """对一条样本的所有字符串叶子做脱敏；返回 (新对象, 商业敏感整句剔除次数, 残留掩码命中)。"""
    dropped_commercial = 0
    residual_fixed = {}
    # 带 tools 的记录：system prompt 是我们自己写的常量（无 PII），整块保护
    protect_system = "tools" in obj
    msgs = obj.get("messages") if isinstance(obj, dict) else None
    for container, key, text in list(iter_text_leaves(obj)):
        if not text:
            continue
        blocks = []
        is_system = (protect_system and isinstance(container, dict)
                     and container.get("role") == "system")
        if is_system:
            blocks = [text]
            text = _SENTINEL.format(0)
        else:
            text, blocks = _protect_blocks(text)
        new = san.sanitize(text)
        # 商业敏感整句剔除：input 与 output 必须同步，否则会教模型「凭空删内容」
        new_c = san.strip_commercial_sentences(new)
        if new_c != new:
            dropped_commercial += 1
            new = new_c
        # 引擎漏掉的残留（实测：邮箱紧贴中文时匹配不到）→ 强制掩码
        new, rc = residual_mask(new)
        for k, v in rc.items():
            residual_fixed[k] = residual_fixed.get(k, 0) + v
        new = _restore_blocks(new, blocks)
        if new != text:
            set_text_field(container, key, new)
    return obj, dropped_commercial, residual_fixed


def scan_residual(texts):
    hits = {}
    for t in texts:
        for name, rx in RESIDUAL.items():
            if rx.search(t):
                hits[name] = hits.get(name, 0) + 1
        for s in _real_secret_hits(t):
            hits["密钥赋值"] = hits.get("密钥赋值", 0) + 1
    return hits


# ── 残留强制掩码 ────────────────────────────────────────────────
# 引擎的正则漏过的形态（实测）：邮箱紧贴中文时匹配不到
#   「…并反馈给support@example.com」→ 邮箱没被替换
# 所以这里补一道：扫到什么就换成什么占位符，并单独计数留证。
_RESIDUAL_MASK = {
    "邮箱": (re.compile(r"(?<![\w.+-])[\w.+-]+@(?![\w-]*\d)[\w-]+\.[a-z]{2,24}\b", re.I), "<EMAIL>"),
    "手机号": (re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"), "<PHONE>"),
    "身份证": (re.compile(r"(?<!\d)\d{17}[\dXx](?!\d)"), "<ID_CARD>"),
    "银行卡": (re.compile(r"(?<!\d)\d{16,19}(?!\d)"), "<CARD_NO>"),
}


def residual_mask(text: str):
    """把引擎漏掉的 PII 强制掩码，返回 (新文本, 各类命中数)。"""
    counts = {}
    for name, (rx, ph) in _RESIDUAL_MASK.items():
        text, n = rx.subn(ph, text)
        if n:
            counts[name] = counts.get(name, 0) + n
    return text, counts


# ── 疑似人名复核清单 ────────────────────────────────────────────
# 中文人名没法用正则穷举（泛化正则会把「客厅总」「汇总」全洗掉）。
# 所以：**引擎按显式词表自动掩码**（词表在内部工作区，不入公开仓库），
# 这里只把「形似人名的片段」报出来给人复核 —— 报，不改。
_HONORIFIC = re.compile(r"[一-龥]{1,2}(?:妈|爸|哥|姐|总|叔|姨)")
_NAME_NOISE = {
    "客厅总", "卫生间总", "汇总", "不要总", "不能总", "回路总", "现场总", "闸总",
    "生间总", "照明总", "实现总", "一个总", "那条总", "差分总", "这总", "那总",
    "他妈", "你妈", "我妈", "是他妈", "在他妈", "妈妈", "宝妈", "大哥大",
    "他总", "它总", "你总", "我总", "会总", "要总", "想总", "的总结", "总结",
}


def name_candidates(texts):
    c = {}
    for t in texts:
        for w in _HONORIFIC.findall(t):
            if w in _NAME_NOISE:
                continue
            c[w] = c.get(w, 0) + 1
    return sorted(c.items(), key=lambda kv: -kv[1])[:20]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sanitizer", required=True, help="corpus-minicpm5/scripts/sanitize.py 路径")
    ap.add_argument("--in", dest="inputs", action="append", required=True)
    ap.add_argument("--out", dest="outputs", action="append", required=True,
                    help="与 --in 一一对应；写 - 表示只审计不落盘")
    ap.add_argument("--no-drop-empty", action="store_true", help="不丢弃脱敏后为空的样本")
    args = ap.parse_args()

    if len(args.inputs) != len(args.outputs):
        raise SystemExit("--in 与 --out 数量必须一致")

    san = load_sanitizer(args.sanitizer)
    print(f"脱敏引擎: {args.sanitizer}\n")
    total_bad = 0
    for src, dst in zip(args.inputs, args.outputs):
        san.STATS.clear()
        n = kept = dropped_empty = commercial = 0
        residual_fixed = {}
        all_texts = []
        out_fp = None
        if dst != "-":
            Path(dst).parent.mkdir(parents=True, exist_ok=True)
            out_fp = open(dst, "w", encoding="utf-8")
        for line in open(src, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            n += 1
            obj = json.loads(line)
            obj, c, rf = sanitize_obj(san, obj)
            commercial += c
            for k, v in rf.items():
                residual_fixed[k] = residual_fixed.get(k, 0) + v
            texts = [t for _, _, t in iter_text_leaves(obj)]
            all_texts.extend(texts)
            if not any(t.strip() for t in texts):
                dropped_empty += 1
                if out_fp and not args.no_drop_empty:
                    continue
            kept += 1
            if out_fp:
                out_fp.write(json.dumps(obj, ensure_ascii=False) + "\n")
        if out_fp:
            out_fp.close()

        if n > 0 and kept == 0 and not args.no_drop_empty:
            print(f"── {os.path.basename(src)}")
            print(f"   ❌ 输入 {n} 条却产出 0 条 —— 工具坏了（不是干净）")
            print("      多半是遍历范围写错导致所有文本被当空丢弃")
            total_bad += 1
            print()
            continue
        stats = san.stats_snapshot()
        residual = scan_residual(all_texts)
        print(f"── {os.path.basename(src)}")
        print(f"   样本 {n} → 保留 {kept}（脱敏后为空丢弃 {dropped_empty}）"
              f"｜商业敏感句命中样本 {commercial}")
        if stats:
            top = ", ".join(f"{k}×{v}" for k, v in list(stats.items())[:12])
            print(f"   脱敏命中: {top}")
        else:
            print("   脱敏命中: 无")
        if residual_fixed:
            print(f"   引擎漏掉、我补掩码的: {residual_fixed}")
        cand = name_candidates(all_texts)
        if cand:
            print(f"   疑似人名复核清单（只报不改）: {cand[:12]}")
        if residual:
            print(f"   ⚠️ 残留扫描命中: {residual}")
            total_bad += 1
        else:
            print("   ✅ 残留扫描: 干净")
        print()

    if total_bad:
        print(f"❌ {total_bad} 个文件仍有残留 PII，不要拿去训练")
        return 1
    print("✅ 全部文件脱敏完成且残留扫描干净")
    return 0


if __name__ == "__main__":
    sys.exit(main())
