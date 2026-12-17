#!/usr/bin/env python3
"""HF safetensors → llama.cpp GGUF（MiniCPM5-1B / 标准 Llama 架构）。

为什么不用 mlx_lm 自带的 GGUF 导出：
  mlx_lm 只写 token_list/scores/token_type，缺 merges / ggml.pre / chat_template，
  llama.cpp 直接拒绝加载（invalid gguf type for tokenizer.ggml.token_type）。

**q/k 必须做 head 内行置换（2026-12-03 血泪教训，别删这段）**
  HF/MLX 检查点里 q_proj/k_proj 的行序是「每个 head 内 d0..d127」，
  而 llama.cpp 的 llama 架构按「interleaved」行序读（d0,d64,d1,d65,…，
  也就是 GPT-J 式的相邻维配对，而不是 NeoX 式的对半配对）。
  不置换 → 权重能加载、能生成，但注意力全错 → 输出是空/乱码/复读。
  官方基线 GGUF 用的就是置换后的行序（与 mlx_lm 的 permute_weights 一致），
  实测：置换后与官方逐行相关 0.997（余下误差就是 Q4 量化噪声）。
  ⚠️ 之前这文件的注释写成「llama.cpp 不做逆置换，所以不要置换」，方向反了。

另外三件事：
  - 名称：model.layers.N.self_attn.q_proj.weight → blk.N.attn_q.weight
  - 布局：HF [out, in] → GGUF [in, out]（转置）
  - dtype：norm 一维张量保持 F32（llama.cpp 的 RMSNorm 要求），其余 F16
  - 元数据：词表/merges/chat_template 从官方 GGUF 模板整体搬运

用法：
  python3 hf_to_gguf.py --hf <含 model.safetensors 的目录> --template <官方.gguf> --out <输出.gguf>
"""
import argparse
import json
import struct
from pathlib import Path

import numpy as np
from gguf import GGUFReader, GGUFValueType, GGUFWriter


def read_safetensors(path: Path):
    """自己解析 safetensors，兼容 BF16（官方库不支持 numpy 读 bf16）。

    BF16 → FP32：bf16 就是 fp32 的高 16 位，左移 16 位即可。
    """
    with open(path, "rb") as f:
        (header_len,) = struct.unpack("<Q", f.read(8))
        header = json.loads(f.read(header_len))
        base = 8 + header_len
        for name, info in header.items():
            if name == "__metadata__":
                continue
            start, end = info["data_offsets"]
            f.seek(base + start)
            raw = f.read(end - start)
            dtype = info["dtype"]
            if dtype == "BF16":
                u16 = np.frombuffer(raw, dtype=np.uint16).astype(np.uint32)
                arr = (u16 << 16).view(np.float32)
            elif dtype == "F16":
                arr = np.frombuffer(raw, dtype=np.float16)
            elif dtype == "F32":
                arr = np.frombuffer(raw, dtype=np.float32)
            elif dtype in ("I64", "I32", "U8"):
                arr = np.frombuffer(raw, dtype=np.int64 if dtype == "I64" else (np.int32 if dtype == "I32" else np.uint8))
            else:
                raise SystemExit(f"未支持的 dtype: {dtype} ({name})")
            yield name, arr.reshape(info["shape"])

LAYER_MAP = {
    "self_attn.q_proj.weight": "attn_q.weight",
    "self_attn.k_proj.weight": "attn_k.weight",
    "self_attn.v_proj.weight": "attn_v.weight",
    "self_attn.o_proj.weight": "attn_output.weight",
    "mlp.gate_proj.weight": "ffn_gate.weight",
    "mlp.up_proj.weight": "ffn_up.weight",
    "mlp.down_proj.weight": "ffn_down.weight",
    "input_layernorm.weight": "attn_norm.weight",
    "post_attention_layernorm.weight": "ffn_norm.weight",
}


def map_name(hf_name: str) -> str:
    if hf_name == "model.embed_tokens.weight":
        return "token_embd.weight"
    if hf_name == "model.norm.weight":
        return "output_norm.weight"
    if hf_name == "lm_head.weight":
        return "output.weight"
    if hf_name.startswith("model.layers."):
        rest = hf_name[len("model.layers.") :]
        idx, _, tail = rest.partition(".")
        if tail in LAYER_MAP:
            return f"blk.{idx}.{LAYER_MAP[tail]}"
    raise KeyError(f"未映射的权重名: {hf_name}")


def permute_qk(arr: np.ndarray, n_head: int, n_head_kv: int | None = None) -> np.ndarray:
    """q/k 的 head 内行序置换：half-split(d0..d127) → interleaved(d0,d64,d1,d65,…)。

    与 mlx_lm.gguf.permute_weights 完全一致（2026-12-03 逐行相关 0.997 验证过）。
    llama.cpp 的 llama 架构按 interleaved 读 q/k；不置换 → RoPE 配对错乱 → 输出崩坏。
    """
    if n_head_kv is not None and n_head != n_head_kv:
        n_head = n_head_kv
    shape = arr.shape
    r = arr.reshape(n_head, 2, shape[0] // n_head // 2, *shape[1:])
    return r.swapaxes(1, 2).reshape(shape)


def copy_metadata(src_path, writer):
    """按文件里的真实字节解析 KV。

    不用 gguf-py 的 ReaderField 读数组：实测它在部分 GGUF（数组数据内联存放的）
    会算错数据偏移，把 tokenizer.ggml.token_type 读成 5,6,7,8…（实际是全 3 = CONTROL），
    照抄过去会让 <s> 之类特殊 token 失去 special 标记，表现为 chat 模板少了 <s>、输出为空。
    """
    for key, vtype, value in parse_kv(src_path):
        if key.startswith("GGUF."):
            continue  # 版本/张量数/KV 数由 writer 自己维护
        if vtype == GGUFValueType.ARRAY:
            elem, vals = value
            writer.add_key_value(key, vals, GGUFValueType.ARRAY, sub_type=elem)
        else:
            writer.add_key_value(key, value, vtype)


def parse_kv(path):
    """顺序解析 GGUF 的 KV 段，返回 [(key, vtype, value)]。

    value 形如：标量 → python 标量；数组 → (元素类型, [值...])
    """
    with open(path, "rb") as f:
        buf = f.read(16 * 1024 * 1024)
    (kvc,) = struct.unpack_from("<Q", buf, 16)
    off = 24
    out = []
    for _ in range(kvc):
        key, off = _read_str(buf, off)
        (vtype_raw,) = struct.unpack_from("<I", buf, off)
        vtype = GGUFValueType(vtype_raw)
        off += 4
        if vtype == GGUFValueType.STRING:
            s, off = _read_str(buf, off)
            out.append((key, vtype, s))
        elif vtype == GGUFValueType.ARRAY:
            (etype_raw,) = struct.unpack_from("<I", buf, off)
            etype = GGUFValueType(etype_raw)
            off += 4
            (n,) = struct.unpack_from("<Q", buf, off)
            off += 8
            if etype == GGUFValueType.STRING:
                items = []
                for _ in range(n):
                    s, off = _read_str(buf, off)
                    items.append(s)
                out.append((key, vtype, (etype, items)))
            else:
                sz = _NUM_SIZE.get(int(etype_raw), 4)
                raw = buf[off : off + n * sz]
                off += n * sz
                dt = {1: "<u1", 2: "<u2", 3: "<i2", 4: "<u4", 5: "<i4", 6: "<f4", 10: "<u8", 11: "<i8", 12: "<f8"}.get(int(etype_raw))
                items = list(np.frombuffer(raw, dtype=dt)) if dt else []
                out.append((key, vtype, (etype, items)))
        else:
            sz = _NUM_SIZE.get(int(vtype_raw), 4)
            raw = buf[off : off + sz]
            off += sz
            if vtype == GGUFValueType.BOOL:
                out.append((key, vtype, bool(raw[0])))
            elif vtype == GGUFValueType.FLOAT32:
                out.append((key, vtype, float(np.frombuffer(raw, dtype="<f4")[0])))
            else:
                dt = {0: "<u1", 1: "<i1", 2: "<u2", 3: "<i2", 4: "<u4", 5: "<i4", 10: "<u8", 11: "<i8"}.get(int(vtype_raw), "<u4")
                out.append((key, vtype, int(np.frombuffer(raw, dtype=dt)[0])))
    return out


_NUM_SIZE = {0: 1, 1: 1, 2: 2, 3: 2, 4: 4, 5: 4, 6: 4, 7: 1, 10: 8, 11: 8, 12: 8}


def _read_str(buf, off):
    (n,) = struct.unpack_from("<Q", buf, off)
    off += 8
    s = buf[off : off + n].decode("utf-8", "replace")
    return s, off + n


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--hf", required=True, help="含 model.safetensors 的目录")
    ap.add_argument("--template", required=True, help="官方 GGUF（提供词表/模板元数据）")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    hf_dir = Path(args.hf)
    tpl = GGUFReader(args.template)

    arch = tpl.fields["general.architecture"].contents()
    writer = GGUFWriter(args.out, arch)
    copy_metadata(args.template, writer)
    writer.add_key_value("general.file_type", 1, GGUFValueType.UINT32)  # F16

    files = sorted(hf_dir.glob("*.safetensors"))
    if not files:
        raise SystemExit(f"{hf_dir} 下没有 safetensors")

    tpl_shapes = {t.name: tuple(t.shape) for t in tpl.tensors}
    cfg = {}
    cfg_path = hf_dir / "config.json"
    if cfg_path.exists():
        cfg = json.loads(cfg_path.read_text())
    n_head = int(cfg.get("num_attention_heads", 0) or 0)
    n_head_kv = int(cfg.get("num_key_value_heads", n_head) or n_head)
    written = set()
    for fp in files:
        for hf_name, arr in read_safetensors(fp):
            gguf_name = map_name(hf_name)
            # q/k 行序置换（见模块 docstring）
            if gguf_name.endswith("attn_q.weight") and n_head:
                arr = permute_qk(arr, n_head, n_head)
            elif gguf_name.endswith("attn_k.weight") and n_head:
                arr = permute_qk(arr, n_head, n_head_kv)
            if arr.ndim == 2:
                # 注意：gguf-py 的 writer 会自己把 shape 反转成 ne 顺序，
                # 所以这里保持 HF 的 [out, in] 原样传入，不要手动转置，
                # 否则 GGUF 里的 ne[0]/ne[1] 会整个对调，模型能加载但输出全空。
                arr = arr.astype(np.float16)
            else:
                arr = arr.astype(np.float32)  # norm 张量必须是 F32
            want = tpl_shapes.get(gguf_name)
            if want is not None and tuple(arr.shape) != tuple(reversed(want)):
                raise SystemExit(
                    f"形状不符 {gguf_name}: 转换后 {arr.shape} vs 模板(HF序) {tuple(reversed(want))}"
                )
            writer.add_tensor(gguf_name, arr)
            written.add(gguf_name)

    missing = set(tpl_shapes) - written
    if missing:
        raise SystemExit(f"缺少张量: {sorted(missing)[:10]}")

    writer.open_output_file(args.out)
    writer.write_header_to_file()
    writer.write_kv_data_to_file()
    writer.write_tensors_to_file()
    writer.close()
    print(f"已写出 {args.out}（{len(written)} 个张量）")


if __name__ == "__main__":
    main()
