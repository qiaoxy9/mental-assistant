"""Merge the selected Psy LoRA adapter and export a Q4_K_M GGUF."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

os.environ.setdefault("USE_TF", "0")
os.environ.setdefault("HF_HUB_OFFLINE", "1")


def merge_adapter(base, adapter, output):
    import torch
    from peft import PeftModel
    from transformers import AutoModelForCausalLM, AutoTokenizer

    torch.set_num_threads(4)
    model = AutoModelForCausalLM.from_pretrained(base, local_files_only=True, dtype=torch.float16)
    merged = PeftModel.from_pretrained(model, adapter, local_files_only=True).merge_and_unload(safe_merge=True)
    merged.config.use_cache = True
    merged.save_pretrained(output, safe_serialization=True, max_shard_size="4GB")
    AutoTokenizer.from_pretrained(adapter, local_files_only=True).save_pretrained(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True, type=Path, help="Local Qwen2.5-7B-Instruct snapshot")
    parser.add_argument("--adapter", type=Path, default=Path(__file__).resolve().parent / "adapter")
    parser.add_argument("--converter", required=True, type=Path, help="llama.cpp convert_hf_to_gguf.py")
    parser.add_argument("--quantizer", required=True, type=Path, help="llama-quantize executable")
    parser.add_argument("--output", required=True, type=Path, help="Path for the new GGUF file")
    options = parser.parse_args()

    base = options.base.resolve(strict=True)
    adapter = options.adapter.resolve(strict=True)
    converter = options.converter.resolve(strict=True)
    quantizer = options.quantizer.resolve(strict=True)
    output = options.output.resolve()
    if output.exists():
        parser.error(f"output already exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)

    with TemporaryDirectory(prefix="psy-export-", dir=output.parent) as folder:
        work = Path(folder)
        merged = work / "merged"
        f16 = work / "model-f16.gguf"
        quantized = work / "model-q4_k_m.gguf"
        merge_adapter(base, adapter, merged)
        subprocess.run(
            [sys.executable, str(converter), str(merged), "--outfile", str(f16), "--outtype", "f16"],
            check=True,
        )
        subprocess.run([str(quantizer), str(f16), str(quantized), "Q4_K_M", "8"], check=True)
        quantized.rename(output)
    print(output)


if __name__ == "__main__":
    main()
