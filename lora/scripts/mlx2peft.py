"""MLX LoRA adapter → PEFT 格式（供 convert_lora_to_gguf.py 使用）

MLX 与 PEFT 的 A/B 矩阵方向相反，需转置：
  MLX  lora_a[in, r] / lora_b[r, out]
  PEFT lora_A[r, in] / lora_B[out, r]
alpha = scale × rank

用法：
  python mlx2peft.py --adapter adapter.safetensors --out peft/
"""
import os, json, re, argparse
import mlx.core as mx


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adapter", default=os.environ.get("ADAPTER", "adapter.safetensors"),
                    help="MLX adapter 文件")
    ap.add_argument("--out", default=os.environ.get("OUTDIR", "peft"),
                    help="输出 PEFT 目录")
    ap.add_argument("--config", default=None,
                    help="adapter_config.json（默认取 adapter 同目录）")
    a = ap.parse_args()

    cfg_path = a.config or os.path.join(os.path.dirname(os.path.abspath(a.adapter)), "adapter_config.json")
    if not os.path.exists(a.adapter):
        raise SystemExit(f"adapter 不存在: {a.adapter}")
    if not os.path.exists(cfg_path):
        raise SystemExit(f"config 不存在: {cfg_path}（用 --config 指定）")

    cfg = json.load(open(cfg_path))
    lp = cfg["lora_parameters"]
    SCALE, RANK = float(lp["scale"]), int(lp["rank"])
    ALPHA = SCALE * RANK
    print(f"  rank={RANK} scale={SCALE} → alpha={ALPHA}")

    ad = mx.load(a.adapter)
    pairs = {k[:-len(".lora_a")]: (ad[k], ad[k[:-len(".lora_a")] + ".lora_b"])
             for k in ad if k.endswith(".lora_a")}
    print(f"  LoRA 对: {len(pairs)}")

    out, targets = {}, set()
    for stem, (A, B) in pairs.items():
        m = re.match(r"language_model\.(.*)\.([^.]+)$", stem)
        if not m:
            continue
        body, proj = m.group(1), m.group(2)
        ns = f"base_model.model.{body}.{proj}"
        out[ns + ".lora_A.weight"] = A.T
        out[ns + ".lora_B.weight"] = B.T
        targets.add(proj)

    os.makedirs(a.out, exist_ok=True)
    mx.eval(list(out.values()))
    mx.save_safetensors(os.path.join(a.out, "adapter_model.safetensors"), out)
    json.dump({"peft_type": "LORA", "task_type": "CAUSAL_LM", "r": RANK, "lora_alpha": ALPHA,
               "lora_dropout": 0.0, "bias": "none", "inference_mode": True,
               "target_modules": sorted(targets),
               "base_model_name_or_path": "Qwen/Qwen3.5-0.8B"},
              open(os.path.join(a.out, "adapter_config.json"), "w"), indent=2)
    print(f"  ✓ {len(out)} tensor → {a.out}")


if __name__ == "__main__":
    main()
